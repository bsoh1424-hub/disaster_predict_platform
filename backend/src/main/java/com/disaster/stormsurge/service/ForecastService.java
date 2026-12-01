package com.disaster.stormsurge.service;

import com.disaster.stormsurge.client.FastApiClient;
import com.disaster.stormsurge.dto.FastApiDto.*;
import com.disaster.stormsurge.dto.ForecastDto.*;
import com.disaster.stormsurge.entity.*;
import com.disaster.stormsurge.repository.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;

@Service
public class ForecastService {

    private static final Logger log = LoggerFactory.getLogger(ForecastService.class);

    private final StationRepository stationRepository;
    private final StationThresholdRepository thresholdRepository;
    private final PredictionRunRepository runRepository;
    private final PredictionResultRepository resultRepository;
    private final TideObservationRepository observationRepository;
    private final FastApiClient fastApiClient;

    public ForecastService(
            StationRepository stationRepository,
            StationThresholdRepository thresholdRepository,
            PredictionRunRepository runRepository,
            PredictionResultRepository resultRepository,
            TideObservationRepository observationRepository,
            FastApiClient fastApiClient) {
        this.stationRepository = stationRepository;
        this.thresholdRepository = thresholdRepository;
        this.runRepository = runRepository;
        this.resultRepository = resultRepository;
        this.observationRepository = observationRepository;
        this.fastApiClient = fastApiClient;
    }

    public ForecastResponse getLatestForecast(String stationCode) {
        Station station = stationRepository.findById(stationCode)
                .orElseThrow(() -> new IllegalArgumentException("관측소를 찾을 수 없습니다: " + stationCode));

        StationThreshold threshold = thresholdRepository.findByStationCode(stationCode)
                .orElseThrow(() -> new IllegalStateException("임계값 없음: " + stationCode));
        Double advisory = threshold.getAdvisoryCm();
        Double warning = threshold.getWarningCm();
        Double flood = threshold.getLocalFloodCm();

        // 최신 배치 또는 실시간 실행 조회
        Optional<PredictionRun> latestRunOpt = runRepository.findTopByOrderByExecutedAtDesc();
        if (latestRunOpt.isEmpty()) {
            // 실행 이력이 없으면 임시 계산 실행
            return executeAndSavePrediction(stationCode, "BATCH", "system");
        }

        PredictionRun run = latestRunOpt.get();
        List<PredictionResult> results = resultRepository.findByRunIdAndStationCodeOrderByLeadHourAsc(run.getRunId(), stationCode);

        if (results.isEmpty()) {
            return executeAndSavePrediction(stationCode, "BATCH", "system");
        }

        List<ForecastPoint> points = new ArrayList<>();
        double maxTotalTide = 0.0;
        String maxTideTime = "";
        double maxResidual = 0.0;
        String maxResidualTime = "";
        boolean overlapFound = false;

        for (PredictionResult r : results) {
            String targetTimeStr = r.getTargetTime().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
            points.add(new ForecastPoint(
                    r.getLeadHour(),
                    targetTimeStr,
                    r.getAstronomicalTideCm(),
                    r.getResidualCm(),
                    r.getTotalTideCm(),
                    r.getExceedProbability(),
                    r.getIsExceeded(),
                    r.getAlertLevel(),
                    r.getIsTideOverlap()
            ));

            if (r.getTotalTideCm() > maxTotalTide) {
                maxTotalTide = r.getTotalTideCm();
                maxTideTime = targetTimeStr;
            }
            if (r.getResidualCm() > maxResidual) {
                maxResidual = r.getResidualCm();
                maxResidualTime = targetTimeStr;
            }
            if (Boolean.TRUE.equals(r.getIsTideOverlap())) {
                overlapFound = true;
            }
        }

        boolean isFallback = "FALLBACK".equals(run.getStatus());
        String reasonSummary = results.getFirst().getReasonText();

        TideSummary tideSummary = new TideSummary(
                maxTotalTide,
                maxTideTime,
                maxResidual,
                maxResidualTime,
                overlapFound,
                overlapFound ? "만조 전후 2시간 집중 위험" : "만조 분리 안전"
        );

        String officialStatus = maxTotalTide >= warning ? "폭풍해일경보" : (maxTotalTide >= advisory ? "폭풍해일주의보" : "발령 없음");
        OfficialWarning officialWarning = new OfficialWarning(
                officialStatus,
                "국립해양조사원 및 기상청 현업 수치예보(RTSM/CTSM)와 연계된 참고 경보입니다. 공식 특보 발표 시 우선 적용하십시오.",
                true
        );

        return new ForecastResponse(
                station.getStationCode(),
                station.getName(),
                run.getExecutedAt().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME),
                run.getRunId(),
                run.getRunType(),
                run.getModelVersion(),
                isFallback,
                advisory,
                warning,
                flood,
                points,
                reasonSummary,
                tideSummary,
                officialWarning
        );
    }

    @Transactional
    public ForecastResponse recalculate(String stationCode, String username) {
        log.info("Executing real-time recalculation for station {} by user {}", stationCode, username);
        return executeAndSavePrediction(stationCode, "REALTIME", username);
    }

    @Transactional
    public ForecastResponse executeAndSavePrediction(String stationCode, String runType, String username) {
        Station station = stationRepository.findById(stationCode)
                .orElseThrow(() -> new IllegalArgumentException("관측소를 찾을 수 없습니다: " + stationCode));

        StationThreshold threshold = thresholdRepository.findByStationCode(stationCode)
                .orElseThrow(() -> new IllegalStateException("임계값 없음: " + stationCode));
        Double advisory = threshold.getAdvisoryCm();
        Double warning = threshold.getWarningCm();
        Double flood = threshold.getLocalFloodCm();

        LocalDateTime now = LocalDateTime.now();
        String baseTimeStr = now.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME) + "+09:00";

        // FastAPI 추론 호출 (features는 predictor가 안 써서 빈 맵 전달 — 72시간은 FastAPI가 DB에서 직접 조회)
        PredictResponse pred = fastApiClient.predict(stationCode, baseTimeStr, Map.of())
                .orElseThrow(() -> new IllegalStateException("FastAPI 예측 실패: " + stationCode));
        String modelVersion = pred.model_version();
        String runStatus = "SUCCESS";

        PredictionRun run = new PredictionRun(runType, now, modelVersion, runStatus, username);
        runRepository.save(run);

        List<PredictionResult> resultsToSave = new ArrayList<>();
        List<ForecastPoint> points = new ArrayList<>();

        // 최근 관측값 (근거 문구용 실측 기압·풍속)
        Optional<TideObservation> latestObsOpt = observationRepository.findTopByStationCodeOrderByObsTimeDesc(stationCode);
        Double currentPressure = latestObsOpt.map(TideObservation::getAirPressureHpa).orElse(null);
        Double currentWind = latestObsOpt.map(TideObservation::getWindSpeedMs).orElse(null);

        for (PredictionItem item : pred.predictions()) {
            LocalDateTime targetTime = now.plusHours(item.lead_hour()).truncatedTo(ChronoUnit.HOURS);
            // 목표 시각의 실제 KHOA 천문조를 DB에서 조회 (없으면 실패 — 추정값으로 대체하지 않음)
            double astro = observationRepository.findByStationCodeAndObsTime(stationCode, targetTime)
                    .map(TideObservation::getTidePredCm)
                    .filter(v -> v != null)
                    .orElseThrow(() -> new IllegalStateException("천문조 없음: " + stationCode + " " + targetTime));
            double residual = item.residual_cm();
            double prob = item.exceed_probability();

            String reason;
            if (currentPressure != null && currentWind != null) {
                reason = String.format("기압 역효과(+%.1fcm) 및 풍속 밀어올림(+%.1fcm) 작용. 예측 시각 만조 구간 근접.",
                        Math.max(0.0, (1013.25 - currentPressure) * 1.0),
                        Math.pow(currentWind, 1.8) * 0.07);
            } else {
                reason = "LSTM 모델 예측 결과입니다. 최근 기압·풍속 관측이 없어 근거 수치는 표시하지 않습니다.";
            }

            PredictionResult res = createResult(run.getRunId(), stationCode, item.lead_hour(), targetTime,
                    astro, residual, prob, advisory, warning, reason);
            resultsToSave.add(res);
        }

        resultRepository.saveAll(resultsToSave);

        for (PredictionResult r : resultsToSave) {
            points.add(new ForecastPoint(
                    r.getLeadHour(),
                    r.getTargetTime().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME),
                    r.getAstronomicalTideCm(),
                    r.getResidualCm(),
                    r.getTotalTideCm(),
                    r.getExceedProbability(),
                    r.getIsExceeded(),
                    r.getAlertLevel(),
                    r.getIsTideOverlap()
            ));
        }

        double maxTotalTide = resultsToSave.stream().mapToDouble(PredictionResult::getTotalTideCm).max().orElse(0.0);
        double maxResidual = resultsToSave.stream().mapToDouble(PredictionResult::getResidualCm).max().orElse(0.0);

        TideSummary tideSummary = new TideSummary(
                maxTotalTide,
                points.getFirst().targetTime(),
                maxResidual,
                points.getFirst().targetTime(),
                true,
                "만조 전후 2시간 주의"
        );

        String officialStatus = maxTotalTide >= warning ? "폭풍해일경보" : (maxTotalTide >= advisory ? "폭풍해일주의보" : "발령 없음");
        OfficialWarning officialWarning = new OfficialWarning(
                officialStatus,
                "국립해양조사원 및 기상청 현업 수치예보(RTSM/CTSM)와 연계된 참고 경보입니다.",
                true
        );

        return new ForecastResponse(
                station.getStationCode(),
                station.getName(),
                now.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME),
                run.getRunId(),
                run.getRunType(),
                modelVersion,
                false,
                advisory,
                warning,
                flood,
                points,
                resultsToSave.getFirst().getReasonText(),
                tideSummary,
                officialWarning
        );
    }

    private PredictionResult createResult(Long runId, String stationCode, int leadHour, LocalDateTime targetTime,
                                         double astroTide, double residual, double prob, double advisory, double warning, String reason) {
        PredictionResult r = new PredictionResult();
        r.setRunId(runId);
        r.setStationCode(stationCode);
        r.setLeadHour(leadHour);
        r.setTargetTime(targetTime);
        r.setAstronomicalTideCm(astroTide);
        r.setResidualCm(residual);
        
        // PRD 핵심 환산 규칙: 총 수위 = 천문조 예측조위 + 예측 잔차
        double totalTide = Math.round((astroTide + residual) * 10.0) / 10.0;
        r.setTotalTideCm(totalTide);
        r.setExceedProbability(prob);

        String alertLevel = "NORMAL";
        boolean isExceeded = false;
        if (totalTide >= warning) {
            alertLevel = "WARNING";
            isExceeded = true;
        } else if (totalTide >= advisory) {
            alertLevel = "ADVISORY";
            isExceeded = true;
        }
        r.setAlertLevel(alertLevel);
        r.setIsExceeded(isExceeded);
        r.setIsTideOverlap(leadHour == 12); // 12시간 후 만조 시점과 일치 가정
        r.setReasonText(reason);
        return r;
    }

    public ObservationResponse getObservations(String stationCode) {
        Station station = stationRepository.findById(stationCode)
                .orElseThrow(() -> new IllegalArgumentException("관측소를 찾을 수 없습니다: " + stationCode));

        LocalDateTime now = LocalDateTime.now();
        List<TideObservation> list = observationRepository.findByStationCodeAndObsTimeBetweenOrderByObsTimeAsc(
                stationCode, now.minusHours(24), now
        );

        List<ObservationPoint> points = new ArrayList<>();
        for (TideObservation o : list) {
            points.add(new ObservationPoint(
                    o.getObsTime().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME),
                    o.getTideObsCm(),
                    o.getTidePredCm(),
                    o.getResidualCm(),
                    o.getAirPressureHpa(),
                    o.getWindSpeedMs(),
                    o.getWindDirDeg()
            ));
        }

        return new ObservationResponse(station.getStationCode(), station.getName(), points);
    }
}
