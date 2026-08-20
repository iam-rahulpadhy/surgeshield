import React, { useEffect, useRef } from 'react';
import Chart from 'chart.js/auto';

/**
 * Reusable Chart.js wrapper tuned for crisp light-surface readability and clean lifecycle cleanup.
 */
export default function ChartPanel({ title, subtitle, type = 'bar', data, options, height = 250 }) {
  const canvasRef = useRef(null);
  const chartRef = useRef(null);

  useEffect(() => {
    const canvas = canvasRef.current;
    if (!canvas) return undefined;

    if (chartRef.current) {
      chartRef.current.destroy();
    }

    chartRef.current = new Chart(canvas, {
      type,
      data,
      options: {
        responsive: true,
        maintainAspectRatio: false,
        animation: { duration: 300 },
        plugins: {
          legend: {
            position: 'bottom',
            labels: {
              color: '#334155',
              boxWidth: 12,
              padding: 16,
              font: { size: 12, weight: '500', family: 'system-ui, -apple-system, sans-serif' }
            }
          },
          tooltip: {
            backgroundColor: '#0f172a',
            titleColor: '#f8fafc',
            bodyColor: '#e2e8f0',
            padding: 10,
            cornerRadius: 8
          }
        },
        scales: {
          x: {
            ticks: { color: '#475569', font: { size: 12 } },
            grid: { display: false }
          },
          y: {
            beginAtZero: true,
            ticks: { color: '#475569', font: { size: 12 } },
            grid: { color: 'rgba(15, 23, 42, 0.08)' }
          }
        },
        ...options
      }
    });

    return () => {
      if (chartRef.current) {
        chartRef.current.destroy();
        chartRef.current = null;
      }
    };
  }, [type, data, options]);

  return (
    <section className="chart-surface">
      {(title || subtitle) && (
        <div className="chart-head">
          {title && <h3>{title}</h3>}
          {subtitle && <p>{subtitle}</p>}
        </div>
      )}
      <div className="chart-canvas-wrap" style={{ height: `${height}px` }}>
        <canvas ref={canvasRef} />
      </div>
    </section>
  );
}
