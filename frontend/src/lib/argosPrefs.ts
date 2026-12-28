import { useCallback, useEffect, useState } from 'react';

export type ArgosTheme = 'system' | 'light' | 'dark';
export type ArgosLang = 'en' | 'fr';

const THEME_CHOICES: readonly ArgosTheme[] = ['system', 'light', 'dark'];
const LANG_CHOICES: readonly ArgosLang[] = ['en', 'fr'];
const COOKIE_ATTRS = '; path=/; max-age=31536000; SameSite=Lax';

declare global {
  interface Window {
    argosTheme?: {
      get: () => ArgosTheme;
      set: (choice: ArgosTheme) => void;
    };
    argosLang?: {
      get: () => ArgosLang;
      set: (lang: ArgosLang) => void;
    };
  }
}

function readCookie<T extends string>(name: string, allowed: readonly T[]): T | null {
  if (typeof document === 'undefined') return null;
  const match = new RegExp(`(?:^|;\\s*)${name}=([^;]*)`).exec(document.cookie);
  if (!match) return null;
  const value = match[1] as T;
  return allowed.includes(value) ? value : null;
}

export function getArgosTheme(): ArgosTheme {
  if (typeof window !== 'undefined' && window.argosTheme) {
    return window.argosTheme.get();
  }
  return readCookie('argos_theme', THEME_CHOICES) ?? 'system';
}

export function setArgosTheme(choice: ArgosTheme): void {
  if (typeof window !== 'undefined' && window.argosTheme) {
    window.argosTheme.set(choice);
    return;
  }
  if (typeof document !== 'undefined') {
    document.cookie = `argos_theme=${choice}${COOKIE_ATTRS}`;
    document.documentElement.setAttribute('data-theme', choice);
    const meta = document.querySelector<HTMLMetaElement>('meta[name="color-scheme"]');
    if (meta) meta.content = choice === 'system' ? 'light dark' : choice;
  }
  if (typeof window !== 'undefined') {
    window.dispatchEvent(new CustomEvent('argos:themechange', { detail: { theme: choice } }));
  }
}

export function getArgosLangCookie(): ArgosLang | null {
  return readCookie('argos_lang', LANG_CHOICES);
}

export function setArgosLang(lang: ArgosLang): void {
  if (typeof window !== 'undefined' && window.argosLang) {
    window.argosLang.set(lang);
    return;
  }
  if (typeof document !== 'undefined') {
    document.cookie = `argos_lang=${lang}${COOKIE_ATTRS}`;
    document.documentElement.setAttribute('lang', lang);
  }
}

const NEXT_THEME: Record<ArgosTheme, ArgosTheme> = {
  system: 'light',
  light: 'dark',
  dark: 'system',
};

export function useArgosTheme() {
  const [theme, setThemeState] = useState<ArgosTheme>(() => getArgosTheme());

  useEffect(() => {
    const sync = () => setThemeState(getArgosTheme());
    window.addEventListener('argos:themechange', sync);
    return () => window.removeEventListener('argos:themechange', sync);
  }, []);

  const setTheme = useCallback((next: ArgosTheme) => {
    setArgosTheme(next);
    setThemeState(next);
  }, []);

  const cycleTheme = useCallback(() => {
    setTheme(NEXT_THEME[theme]);
  }, [theme, setTheme]);

  return { theme, setTheme, cycleTheme };
}
