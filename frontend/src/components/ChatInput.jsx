import { useState, useRef, useEffect } from 'react';

export default function ChatInput({ onSend, onClear, disabled }) {
  const [text, setText] = useState('');
  const inputRef = useRef(null);

  // Auto-focus on mount and after sending
  useEffect(() => {
    if (!disabled) inputRef.current?.focus();
  }, [disabled]);

  const handleSubmit = (e) => {
    e.preventDefault();
    if (!text.trim() || disabled) return;
    onSend(text.trim());
    setText('');
  };

  const handleKeyDown = (e) => {
    if (e.key === 'Enter' && !e.shiftKey) {
      e.preventDefault();
      handleSubmit(e);
    }
  };

  return (
    <form
      onSubmit={handleSubmit}
      className="flex-shrink-0 px-4 pb-4 pt-2"
    >
      <div className="flex items-end gap-2 glass rounded-2xl p-2 shadow-lg
                      shadow-wce-500/5 border border-slate-200/60
                      focus-within:border-wce-300 focus-within:shadow-wce-500/10
                      transition-all duration-300">
        {/* Clear button */}
        <button
          type="button"
          onClick={onClear}
          title="Clear chat"
          className="flex-shrink-0 w-9 h-9 rounded-xl flex items-center justify-center
                     text-slate-400 hover:text-red-500 hover:bg-red-50
                     transition-all duration-200"
        >
          <svg className="w-4 h-4" fill="none" viewBox="0 0 24 24" stroke="currentColor">
            <path strokeLinecap="round" strokeLinejoin="round" strokeWidth={2}
              d="M19 7l-.867 12.142A2 2 0 0116.138 21H7.862a2 2 0 01-1.995-1.858L5 7m5 4v6m4-6v6m1-10V4a1 1 0 00-1-1h-4a1 1 0 00-1 1v3M4 7h16" />
          </svg>
        </button>

        {/* Text input */}
        <textarea
          ref={inputRef}
          value={text}
          onChange={(e) => setText(e.target.value)}
          onKeyDown={handleKeyDown}
          disabled={disabled}
          placeholder="Ask about WCE — admissions, courses, fees, placements…"
          rows={1}
          className="flex-1 resize-none bg-transparent text-sm text-slate-700
                     placeholder:text-slate-400 focus:outline-none leading-relaxed
                     max-h-32 py-1.5 px-1"
          style={{ minHeight: '36px' }}
        />

        {/* Send button */}
        <button
          type="submit"
          disabled={disabled || !text.trim()}
          className="flex-shrink-0 w-9 h-9 rounded-xl flex items-center justify-center
                     bg-wce-500 text-white shadow-md shadow-wce-500/30
                     hover:bg-wce-600 hover:shadow-lg hover:shadow-wce-500/40
                     disabled:opacity-40 disabled:cursor-not-allowed disabled:shadow-none
                     transition-all duration-200 active:scale-95"
        >
          <svg className="w-4 h-4" fill="none" viewBox="0 0 24 24" stroke="currentColor">
            <path strokeLinecap="round" strokeLinejoin="round" strokeWidth={2.5}
              d="M5 12h14M12 5l7 7-7 7" />
          </svg>
        </button>
      </div>

      <p className="text-center text-[10px] text-slate-400 mt-2">
        WCE SmartBot uses AI. Verify important information from{' '}
        <a
          href="https://walchandsangli.ac.in"
          target="_blank"
          rel="noopener noreferrer"
          className="underline hover:text-wce-500 transition-colors"
        >
          walchandsangli.ac.in
        </a>
      </p>
    </form>
  );
}
