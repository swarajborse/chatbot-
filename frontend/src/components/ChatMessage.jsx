import { useState } from 'react';
import ReactMarkdown from 'react-markdown';
import { sendFeedback } from '../api/chatApi';

export default function ChatMessage({ message }) {
  const isUser = message.role === 'user';
  const [feedback, setFeedback] = useState(null);
  const [sending, setSending] = useState(false);
  const [failed, setFailed] = useState(false);

  const canRate = !isUser && !message.isError && message.question;
  const showSources = !isUser && message.sources && message.sources.length > 0;
  const showMeta = canRate || message.responseTime != null;

  const handleFeedback = async (rating) => {
    if (!canRate || feedback || sending) return;
    setSending(true);
    setFailed(false);
    try {
      await sendFeedback({
        question: message.question,
        answer: message.content,
        rating,
      });
      setFeedback(rating);
    } catch {
      setFailed(true);
    } finally {
      setSending(false);
    }
  };

  const thumbButton = (rating, label) => {
    const active = feedback === rating;
    return (
      <button
        type="button"
        onClick={() => handleFeedback(rating)}
        disabled={!canRate || sending || feedback != null}
        title={label}
        aria-label={label}
        className={`flex items-center gap-1 px-1.5 py-0.5 rounded-md text-[10px] transition-colors ${
          active
            ? 'text-wce-500 bg-wce-50 font-semibold'
            : 'text-slate-400 hover:text-wce-500 hover:bg-wce-50/60'
        } disabled:opacity-50 disabled:cursor-not-allowed`}
      >
        <svg
          className="w-3.5 h-3.5"
          fill={active ? 'currentColor' : 'none'}
          viewBox="0 0 24 24"
          stroke="currentColor"
        >
          {rating === 'up' ? (
            <path
              strokeLinecap="round"
              strokeLinejoin="round"
              strokeWidth={2}
              d="M14 9V5a3 3 0 00-3-3l-4 9v11h11.28a2 2 0 002-1.7l1.38-9a2 2 0 00-2-2.3H14zM7 22H4a2 2 0 01-2-2v-7a2 2 0 012-2h3"
            />
          ) : (
            <path
              strokeLinecap="round"
              strokeLinejoin="round"
              strokeWidth={2}
              d="M10 15V4a2 2 0 00-2-2H4a2 2 0 00-2 2v11a2 2 0 002 2h2m10 0V9a2 2 0 00-2-2h-2m0 0V4a2 2 0 00-2-2H9a2 2 0 00-2 2v2m0 0h9M9 10h2m4 0h2M9 14h6"
            />
          )}
        </svg>
        <span>{rating === 'up' ? 'Good' : 'Bad'}</span>
      </button>
    );
  };

  return (
    <div
      className={`flex items-start gap-3 animate-slide-up ${
        isUser ? 'flex-row-reverse' : ''
      }`}
    >
      {/* Avatar */}
      <div
        className={`w-8 h-8 rounded-full flex items-center justify-center flex-shrink-0 shadow-md ${
          isUser
            ? 'bg-gradient-to-br from-slate-600 to-slate-800 shadow-slate-500/20'
            : 'bg-gradient-to-br from-wce-500 to-wce-700 shadow-wce-500/20'
        }`}
      >
        <span className="text-white text-xs font-bold">
          {isUser ? 'U' : 'W'}
        </span>
      </div>

      {/* Bubble */}
      <div
        className={`max-w-[80%] rounded-2xl px-4 py-3 shadow-sm ${
          isUser
            ? 'bg-wce-500 text-white rounded-tr-md'
            : message.isError
            ? 'bg-red-50 border border-red-200 text-red-800 rounded-tl-md'
            : 'bg-white border border-slate-100 text-slate-700 rounded-tl-md'
        }`}
      >
        {isUser ? (
          <p className="text-sm leading-relaxed">{message.content}</p>
        ) : (
          <div className="chat-markdown text-sm">
            <ReactMarkdown>{message.content}</ReactMarkdown>
          </div>
        )}

        {/* Source citations */}
        {!isUser && message.sources && message.sources.length > 0 && (
          <div className="mt-3 pt-2.5 border-t border-slate-100">
            <p className="text-[10px] font-semibold text-slate-400 uppercase tracking-wider mb-1.5">
              Sources
            </p>
            <div className="flex flex-col gap-1">
              {message.sources.map((src, i) => (
                <a
                  key={i}
                  href={src.url}
                  target="_blank"
                  rel="noopener noreferrer"
                  className="group flex items-center gap-1.5 text-xs text-wce-500
                             hover:text-wce-400 transition-colors"
                >
                  <svg
                    className="w-3 h-3 text-wce-300 group-hover:text-wce-400 transition-colors flex-shrink-0"
                    fill="none" viewBox="0 0 24 24" stroke="currentColor"
                  >
                    <path strokeLinecap="round" strokeLinejoin="round" strokeWidth={2}
                      d="M10 6H6a2 2 0 00-2 2v10a2 2 0 002 2h10a2 2 0 002-2v-4M14 4h6m0 0v6m0-6L10 14" />
                  </svg>
                  <span className="truncate underline underline-offset-2 decoration-wce-200
                                   group-hover:decoration-wce-400 transition-colors">
                    {src.title}
                  </span>
                  {src.documentType === 'PDF' && (
                    <span className="text-[9px] px-1.5 py-0.5 rounded bg-wce-50 text-wce-600 font-medium flex-shrink-0">
                      {src.pageNumber ? `PDF p.${src.pageNumber}` : 'PDF'}
                    </span>
                  )}
                  <span className="text-[9px] text-slate-300 ml-auto flex-shrink-0">
                    {Math.round(src.relevanceScore * 100)}%
                  </span>
                </a>
              ))}
            </div>
          </div>
        )}

        {/* Meta row: response time + feedback */}
        {showMeta && (
          <div
            className={`flex items-center gap-2 flex-wrap ${
              showSources ? 'mt-2 pt-2 border-t border-slate-100' : 'mt-2'
            }`}
          >
            {message.responseTime != null && (
              <p className="text-[10px] text-slate-300">
                Answered in {(message.responseTime / 1000).toFixed(1)}s
              </p>
            )}

            {canRate && (
              <div className="flex items-center gap-1 ml-auto">
                {feedback ? (
                  <span className="text-[10px] text-wce-500 font-medium animate-fade-in">
                    Thanks for the feedback!
                  </span>
                ) : (
                  <>
                    {thumbButton('up', 'Good response')}
                    {thumbButton('down', 'Bad response')}
                  </>
                )}
              </div>
            )}
          </div>
        )}

        {failed && (
          <p className="mt-1 text-[10px] text-red-400 text-right">
            Couldn't save feedback — please try again.
          </p>
        )}
      </div>
    </div>
  );
}
