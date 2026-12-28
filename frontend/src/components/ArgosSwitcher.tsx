import { useEffect, useId, useRef, useState, type FC } from 'react';
import { useTranslation } from 'react-i18next';

interface SuiteApp {
  code: string;
  short: string;
  name: string;
  iconBase: string;
  href: string;
  current?: boolean;
  descKey: string;
  descFallback: string;
}

const SUITE_APPS: SuiteApp[] = [
  {
    code: 'AS-PTL',
    short: 'PTL',
    name: 'Argos Portal',
    iconBase: '/argos-ui/dist/brand/portal',
    href: 'https://devdownin.github.io/Argos/',
    descKey: 'header.suitePortal',
    descFallback: 'Suite hub & Compose stack',
  },
  {
    code: 'AS-ARC',
    short: 'ARC',
    name: 'Argos Architect',
    iconBase: '/argos-ui/dist/brand/architect',
    href: 'http://localhost:8765/',
    descKey: 'header.suiteArchitect',
    descFallback: 'Architecture audit & manifests',
  },
  {
    code: 'AS-EXP',
    short: 'EXP',
    name: 'Argos Explorer',
    iconBase: '/argos-ui/dist/brand/explorer',
    href: 'http://localhost:8080/',
    descKey: 'header.suiteExplorer',
    descFallback: 'Kafka & Flink SQL observation',
  },
  {
    code: 'AS-SUP',
    short: 'SUP',
    name: 'Argos Supervisor',
    iconBase: '/argos-ui/dist/brand/supervisor',
    href: 'http://localhost:8081/',
    descKey: 'header.suiteSupervisor',
    descFallback: 'Governed supervision & AMIS',
  },
  {
    code: 'AS-RAG',
    short: 'RAG',
    name: 'Argos RAG',
    iconBase: '/argos-ui/dist/brand/rag',
    href: '/',
    current: true,
    descKey: 'header.suiteCurrent',
    descFallback: 'Current application',
  },
  {
    code: 'AS-PKT',
    short: 'PKT',
    name: 'Argos Pocket',
    iconBase: '/argos-ui/dist/brand/pocket',
    href: 'https://devdownin.github.io/kex-pocket/',
    descKey: 'header.suitePocket',
    descFallback: 'Android SRE cockpit',
  },
];

const ArgosSwitcher: FC = () => {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  const panelId = useId();
  const containerRef = useRef<HTMLDivElement>(null);
  const triggerRef = useRef<HTMLButtonElement>(null);

  useEffect(() => {
    if (!open) return;
    const onPointerDown = (event: MouseEvent) => {
      if (containerRef.current && !containerRef.current.contains(event.target as Node)) {
        setOpen(false);
      }
    };
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape') {
        setOpen(false);
        triggerRef.current?.focus();
      }
    };
    document.addEventListener('mousedown', onPointerDown);
    document.addEventListener('keydown', onKeyDown);
    return () => {
      document.removeEventListener('mousedown', onPointerDown);
      document.removeEventListener('keydown', onKeyDown);
    };
  }, [open]);

  const label = t('header.suiteSwitcher', 'Argos applications');

  return (
    <div ref={containerRef} className="relative">
      <button
        ref={triggerRef}
        type="button"
        onClick={() => setOpen((prev) => !prev)}
        aria-expanded={open}
        aria-controls={panelId}
        aria-label={label}
        title={label}
        className="flex items-center gap-1 px-2 py-1.5 rounded-md hover:bg-surface-container-high text-on-surface-variant hover:text-on-surface transition-colors"
      >
        <span aria-hidden="true" className="material-symbols-outlined text-[18px]">apps</span>
        <span className="hidden lg:inline text-[12px] font-medium">Suite</span>
      </button>

      {open && (
        <nav
          id={panelId}
          aria-label={label}
          className="absolute right-0 top-full mt-2 w-72 rounded-xl border border-outline-variant bg-surface-container p-2 shadow-xl z-50"
        >
          <p className="px-2.5 py-1.5 text-[11px] font-semibold uppercase tracking-[0.06em] text-on-surface-variant">
            {label}
          </p>
          <ul className="space-y-0.5">
            {SUITE_APPS.map((app) => (
              <li key={app.code}>
                <a
                  href={app.href}
                  aria-current={app.current ? 'page' : undefined}
                  target={app.current ? undefined : '_blank'}
                  rel={app.current ? undefined : 'noreferrer'}
                  onClick={() => setOpen(false)}
                  className={`flex items-center gap-2.5 px-2.5 py-2 rounded-lg transition-colors ${
                    app.current
                      ? 'bg-primary-container text-on-primary-container font-semibold'
                      : 'text-on-surface hover:bg-surface-container-high'
                  }`}
                >
                  <img
                    src={`${app.iconBase}.svg`}
                    alt=""
                    className="w-6 h-6 shrink-0 brand-light"
                  />
                  <img
                    src={`${app.iconBase}-dark.svg`}
                    alt=""
                    className="w-6 h-6 shrink-0 brand-dark"
                  />
                  <span className="min-w-0 flex-1">
                    <span className="block text-[13px] leading-tight truncate">{app.name}</span>
                    <span className="block text-[11px] font-normal text-on-surface-variant truncate">
                      {t(app.descKey, app.descFallback)}
                    </span>
                  </span>
                  <span className="text-[10px] font-mono font-semibold px-1.5 py-0.5 rounded bg-surface-container-highest text-on-surface-variant">
                    {app.short}
                  </span>
                </a>
              </li>
            ))}
          </ul>
        </nav>
      )}
    </div>
  );
};

export default ArgosSwitcher;
