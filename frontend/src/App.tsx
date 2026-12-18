import { lazy, Suspense } from 'react';
import type { FC } from 'react';
import { BrowserRouter as Router, Routes, Route, Navigate, useLocation } from 'react-router-dom';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import Layout from './components/Layout';
import ErrorBoundary from './components/ErrorBoundary';
import { StartupOverlay } from './components/StartupOverlay';
import SessionGate from './components/SessionGate';
import { LEGACY_ROUTE_REDIRECTS } from './navigation';

// Suggestion 4: Lazy Loading for code splitting
const Activity = lazy(() => import('./pages/Activity'));
const Dashboard = lazy(() => import('./pages/Dashboard'));
const Playground = lazy(() => import('./pages/Playground'));
const Ingestion = lazy(() => import('./pages/Ingestion'));
const Sources = lazy(() => import('./pages/Sources'));
const FineTuning = lazy(() => import('./pages/FineTuning'));
const Comparison = lazy(() => import('./pages/Comparison'));
const Optimization = lazy(() => import('./pages/Optimization'));
const Documentation = lazy(() => import('./pages/Documentation'));
const Documents = lazy(() => import('./pages/Documents'));
const Cleanup = lazy(() => import('./pages/Cleanup'));
const ModelHub = lazy(() => import('./pages/ModelHub'));

const queryClient = new QueryClient({
  defaultOptions: {
    queries: {
      refetchOnWindowFocus: false,
      retry: 1,
    },
  },
});

const LoadingState: FC = () => (
  <div className="flex flex-col items-center justify-center h-64 space-y-4" role="status" aria-live="polite">
    <div className="w-16 h-1 rounded-full bg-primary/15 relative overflow-hidden">
      <div className="absolute inset-0 rounded-full bg-primary animate-progress-fast"></div>
    </div>
    <span className="text-[13px] text-on-surface-variant">Loading…</span>
  </div>
);

/** Redirige une ancienne route vers la nouvelle en conservant les query params (ex. ?doc=…). */
const LegacyRedirect: FC<{ to: string }> = ({ to }) => {
  const location = useLocation();
  return <Navigate to={{ pathname: to, search: location.search }} replace />;
};

function App() {
  return (
    <ErrorBoundary>
      <QueryClientProvider client={queryClient}>
        <SessionGate>
          <Router basename="/">
            <StartupOverlay />
            <Layout>
              <Suspense fallback={<LoadingState />}>
                <Routes>
                  <Route path="/" element={<Dashboard />} />
                  <Route path="/activity" element={<Activity />} />
                  <Route path="/ingestion" element={<Ingestion />} />
                  <Route path="/sources" element={<Sources />} />
                  <Route path="/documents" element={<Documents />} />
                  <Route path="/cleanup" element={<Cleanup />} />
                  <Route path="/fine-tuning" element={<FineTuning />} />
                  <Route path="/playground" element={<Playground />} />
                  <Route path="/comparison" element={<Comparison />} />
                  <Route path="/optimization" element={<Optimization />} />
                  <Route path="/model-hub" element={<ModelHub />} />
                  <Route path="/documentation" element={<Documentation />} />
                  {Object.entries(LEGACY_ROUTE_REDIRECTS).map(([from, to]) => (
                    <Route key={from} path={from} element={<LegacyRedirect to={to} />} />
                  ))}
                  <Route path="*" element={<Navigate to="/" replace />} />
                </Routes>
              </Suspense>
            </Layout>
          </Router>
        </SessionGate>
      </QueryClientProvider>
    </ErrorBoundary>
  );
}

export default App;
