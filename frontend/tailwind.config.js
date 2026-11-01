/** @type {import('tailwindcss').Config} */
export default {
  content: ['./index.html', './src/**/*.{js,ts,jsx,tsx}'],
  theme: {
    extend: {
      colors: {
        wce: {
          50:  '#eeeeff',
          100: '#d0cfff',
          200: '#a8a6f5',
          300: '#7b78e8',
          400: '#5553c7',
          500: '#36348e',
          600: '#2d2b78',
          700: '#242262',
          800: '#1c1a4c',
          900: '#2D1946',
          950: '#120f2d',
        },
        accent: {
          DEFAULT: '#EE2C3C',
          light:   '#FF6B78',
          dark:    '#C41E2A',
        },
      },
      fontFamily: {
        sans: ['Inter', 'system-ui', '-apple-system', 'sans-serif'],
      },
      animation: {
        'fade-in':    'fadeIn 0.4s ease-out',
        'slide-up':   'slideUp 0.35s ease-out',
        'pulse-dot':  'pulseDot 1.4s infinite ease-in-out both',
      },
      keyframes: {
        fadeIn: {
          from: { opacity: '0' },
          to:   { opacity: '1' },
        },
        slideUp: {
          from: { opacity: '0', transform: 'translateY(12px)' },
          to:   { opacity: '1', transform: 'translateY(0)' },
        },
        pulseDot: {
          '0%, 80%, 100%': { transform: 'scale(0)' },
          '40%':           { transform: 'scale(1)' },
        },
      },
    },
  },
  plugins: [],
};
