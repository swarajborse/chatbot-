import { useState, useEffect } from 'react';
import ChatWindow from './components/ChatWindow';
import { checkHealth } from './api/chatApi';

export default function App() {
  const [backendUp, setBackendUp] = useState(null); // null = checking

  useEffect(() => {
    checkHealth()
      .then(() => setBackendUp(true))
      .catch(() => setBackendUp(false));
  }, []);

  return (
    <div className="h-full flex flex-col bg-gradient-to-br from-slate-50 via-white to-wce-50/30">
      {/* ── Header ─────────────────────────────────────────────────── */}
      <header className="flex-shrink-0 glass shadow-sm border-b border-wce-100/40">
        <div className="max-w-4xl mx-auto px-4 py-3 flex items-center gap-3">
          <img
            src="https://walchandsangli.ac.in/wp-content/uploads/fevicon.png"
            alt="WCE Logo"
            className="h-10 w-10 rounded-lg shadow-md object-contain bg-white p-0.5"
          />
          <div className="min-w-0">
            <h1 className="text-lg font-bold text-wce-800 leading-tight tracking-tight">
              WCE SmartBot
            </h1>
            <p className="text-xs text-wce-500/80 truncate">
              Walchand College of Engineering, Sangli · Est. 1947
            </p>
          </div>

          {/* Status badge */}
          <div className="ml-auto flex items-center gap-1.5 text-xs">
            <span
              className={`w-2 h-2 rounded-full ${
                backendUp === true
                  ? 'bg-emerald-400 shadow-emerald-400/40 shadow-sm'
                  : backendUp === false
                  ? 'bg-red-400 shadow-red-400/40 shadow-sm'
                  : 'bg-amber-400 animate-pulse'
              }`}
            />
            <span className="text-slate-400 hidden sm:inline">
              {backendUp === true
                ? 'Online'
                : backendUp === false
                ? 'Offline'
                : 'Connecting…'}
            </span>
          </div>
        </div>
      </header>

      {/* ── Chat ───────────────────────────────────────────────────── */}
      <main className="flex-1 overflow-hidden">
        {backendUp === false ? (
          <div className="h-full flex items-center justify-center px-6">
            <div className="text-center max-w-md animate-fade-in">
              <div className="w-16 h-16 mx-auto mb-4 rounded-2xl bg-red-50 flex items-center justify-center">
                <svg className="w-8 h-8 text-red-400" fill="none" viewBox="0 0 24 24" stroke="currentColor">
                  <path strokeLinecap="round" strokeLinejoin="round" strokeWidth={2}
                    d="M12 9v2m0 4h.01M21 12a9 9 0 11-18 0 9 9 0 0118 0z" />
                </svg>
              </div>
              <h2 className="text-lg font-semibold text-slate-700 mb-2">
                Backend Unavailable
              </h2>
              <p className="text-sm text-slate-500 mb-4">
                The server at <code className="text-wce-500 bg-wce-50 px-1 rounded">localhost:8080</code> is not responding.
                Please make sure the Spring Boot backend is running.
              </p>
              <button
                onClick={() => window.location.reload()}
                className="px-4 py-2 rounded-lg bg-wce-500 text-white text-sm font-medium
                           hover:bg-wce-600 transition-colors shadow-md shadow-wce-500/20"
              >
                Retry Connection
              </button>
            </div>
          </div>
        ) : (
          <ChatWindow />
        )}
      </main>
    </div>
  );
}
