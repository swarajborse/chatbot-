import { useState, useRef, useEffect, useCallback } from 'react';
import ChatMessage from './ChatMessage';
import ChatInput from './ChatInput';
import { sendMessage } from '../api/chatApi';

const SUGGESTED_QUESTIONS = [
  'What courses does WCE offer?',
  'How can I get admission to WCE?',
  'Where can I find the latest fee structure?',
  'Which departments are available?',
  'What facilities are available on campus?',
  'Where can I find placement statistics?',
];

const WELCOME_MESSAGE = {
  role: 'assistant',
  content:
    "Hi! 👋 Welcome to **WCE SmartBot**. I'm here to help you with information about Walchand College of Engineering, Sangli.\n\nYou can ask me about admissions, courses, fees, placements, campus facilities, and more. How can I help you today?",
  sources: [],
};

export default function ChatWindow() {
  const [messages, setMessages] = useState([WELCOME_MESSAGE]);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState(null);
  const bottomRef = useRef(null);

  // Auto-scroll to bottom
  useEffect(() => {
    bottomRef.current?.scrollIntoView({ behavior: 'smooth' });
  }, [messages, loading]);

  const handleSend = useCallback(
    async (question) => {
      if (!question.trim() || loading) return;

      const userMsg = { role: 'user', content: question };
      setMessages((prev) => [...prev, userMsg]);
      setLoading(true);
      setError(null);

      try {
        // Build conversation history from previous messages (exclude welcome message)
        const history = messages
          .filter((m) => m !== WELCOME_MESSAGE && !m.isError)
          .map((m) => ({ role: m.role, content: m.role === 'user' ? m.content : m.content }))
          .slice(-10); // Keep last 10 turns (5 user + 5 assistant)

        const data = await sendMessage(question, history);
        const assistantMsg = {
          role: 'assistant',
          question,
          content: data.answer,
          sources: data.sources || [],
          responseTime: data.responseTimeMs,
        };
        setMessages((prev) => [...prev, assistantMsg]);
      } catch (err) {
        setError(err.message || 'Something went wrong. Please try again.');
        setMessages((prev) => [
          ...prev,
          {
            role: 'assistant',
            content:
              "I'm sorry, I couldn't process your request right now. Please try again or contact the college directly at **+91 233 2300383**.",
            sources: [],
            isError: true,
          },
        ]);
      } finally {
        setLoading(false);
      }
    },
    [loading, messages]
  );

  const handleClear = () => {
    setMessages([WELCOME_MESSAGE]);
    setError(null);
  };

  const handleRetry = () => {
    const lastUserMsg = [...messages].reverse().find((m) => m.role === 'user');
    if (lastUserMsg) {
      // Remove last assistant error message
      setMessages((prev) => {
        const trimmed = [...prev];
        if (trimmed[trimmed.length - 1]?.isError) trimmed.pop();
        return trimmed;
      });
      handleSend(lastUserMsg.content);
    }
  };

  const showSuggestions = messages.length <= 1 && !loading;

  return (
    <div className="h-full flex flex-col max-w-4xl mx-auto">
      {/* ── Messages ─────────────────────────────────────────────── */}
      <div className="flex-1 overflow-y-auto px-4 py-6 space-y-1">
        {messages.map((msg, i) => (
          <ChatMessage key={i} message={msg} />
        ))}

        {/* Typing indicator */}
        {loading && (
          <div className="flex items-start gap-3 animate-fade-in">
            <div className="w-8 h-8 rounded-full bg-gradient-to-br from-wce-500 to-wce-700
                            flex items-center justify-center flex-shrink-0 shadow-md shadow-wce-500/20">
              <span className="text-white text-xs font-bold">W</span>
            </div>
            <div className="bg-white rounded-2xl rounded-tl-md px-5 py-3 shadow-sm border border-slate-100">
              <div className="flex gap-1.5">
                <span className="typing-dot" />
                <span className="typing-dot" />
                <span className="typing-dot" />
              </div>
            </div>
          </div>
        )}

        <div ref={bottomRef} />
      </div>

      {/* ── Suggested questions ──────────────────────────────────── */}
      {showSuggestions && (
        <div className="px-4 pb-2 animate-slide-up">
          <p className="text-xs text-slate-400 mb-2 font-medium">Try asking:</p>
          <div className="flex flex-wrap gap-2">
            {SUGGESTED_QUESTIONS.map((q) => (
              <button
                key={q}
                onClick={() => handleSend(q)}
                className="text-xs px-3 py-1.5 rounded-full border border-wce-200
                           text-wce-600 bg-wce-50/50 hover:bg-wce-100 hover:border-wce-300
                           transition-all duration-200 hover:shadow-sm"
              >
                {q}
              </button>
            ))}
          </div>
        </div>
      )}

      {/* ── Error bar ────────────────────────────────────────────── */}
      {error && (
        <div className="mx-4 mb-2 flex items-center gap-2 px-3 py-2 rounded-lg
                        bg-red-50 border border-red-200 text-red-600 text-xs animate-fade-in">
          <svg className="w-4 h-4 flex-shrink-0" fill="currentColor" viewBox="0 0 20 20">
            <path fillRule="evenodd"
              d="M18 10a8 8 0 11-16 0 8 8 0 0116 0zm-7 4a1 1 0 11-2 0 1 1 0 012 0zm-1-9a1 1 0 00-1 1v4a1 1 0 102 0V6a1 1 0 00-1-1z"
              clipRule="evenodd" />
          </svg>
          <span className="flex-1">{error}</span>
          <button onClick={handleRetry}
            className="font-medium underline hover:text-red-800 transition-colors">
            Retry
          </button>
        </div>
      )}

      {/* ── Input bar ────────────────────────────────────────────── */}
      <ChatInput onSend={handleSend} onClear={handleClear} disabled={loading} />
    </div>
  );
}
