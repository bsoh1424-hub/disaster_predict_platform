'use client';

import { useEffect } from 'react';
import { usePathname } from 'next/navigation';

// JWT exp만 디코딩해서 만료 여부를 본다 (서명은 검증하지 않음).
function decodeJwtExp(token: string): number | null {
  try {
    const part = token.split('.')[1];
    if (!part) return null;
    const b64 = part.replace(/-/g, '+').replace(/_/g, '/');
    const padded = b64 + '='.repeat((4 - (b64.length % 4)) % 4);
    const payload = JSON.parse(atob(padded));
    return typeof payload.exp === 'number' ? payload.exp : null;
  } catch {
    return null;
  }
}

// 앱 로드·페이지 이동 시 토큰 만료를 미리 감지한다.
// 만료됐으면 토큰을 지우고 만료 안내와 함께 로그인 페이지로 이동.
// 로그인·회원가입 페이지에서는 동작하지 않는다.
export default function SessionExpiryCheck() {
  const pathname = usePathname();

  useEffect(() => {
    if (pathname.startsWith('/login') || pathname.startsWith('/register')) return;
    const token = sessionStorage.getItem('token');
    if (!token) return;
    const exp = decodeJwtExp(token);
    if (exp !== null && exp * 1000 < Date.now()) {
      sessionStorage.removeItem('token');
      window.location.href = `/login?expired=1&next=${encodeURIComponent(pathname)}`;
    }
  }, [pathname]);

  return null;
}
