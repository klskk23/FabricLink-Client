import { useTranslation } from "react-i18next";
import { formatRate, niceMax } from "../lib/format";
import { CHART_SECONDS, type Sample } from "../state/app";

const W = 600;
const H = 120;

/** SVG points of one series, newest sample at the right edge. */
export function seriesPoints(values: number[], max: number, slots = CHART_SECONDS): [number, number][] {
  const offset = slots - values.length;
  return values.map((v, i) => [((offset + i) / (slots - 1)) * W, H - (Math.min(v, max) / max) * (H - 4)]);
}

function linePath(points: [number, number][]): string {
  return points.map(([x, y], i) => `${i ? "L" : "M"}${x.toFixed(1)},${y.toFixed(1)}`).join("");
}

function areaPath(points: [number, number][]): string {
  if (points.length < 2) return "";
  return `${linePath(points)}L${points[points.length - 1][0].toFixed(1)},${H}L${points[0][0].toFixed(1)},${H}Z`;
}

/** Download and upload rates over the last 60 seconds. */
export function RateChart({ samples }: { samples: Sample[] }) {
  const { t } = useTranslation();
  const rx = samples.map((s) => s.rx);
  const tx = samples.map((s) => s.tx);
  const max = niceMax(Math.max(0, ...rx, ...tx));
  const series = [
    { id: "down", label: t("traffic.down"), values: rx, color: "var(--chart-down)" },
    { id: "up", label: t("traffic.up"), values: tx, color: "var(--chart-up)" },
  ];
  const last = samples[samples.length - 1];
  const summary = last ? t("traffic.chartSummary", { down: formatRate(last.rx), up: formatRate(last.tx) }) : "";

  return (
    <figure className="flex flex-col gap-2" data-testid="rate-chart" data-samples={samples.length}>
      <figcaption className="flex items-center justify-between text-xs text-on-surface-variant">
        <span>{t("traffic.chart")}</span>
        <span className="flex items-center gap-3">
          {series.map((s) => (
            <span key={s.id} className="inline-flex items-center gap-1.5">
              <span aria-hidden="true" className="h-0.5 w-3 rounded" style={{ background: s.color }} />
              {s.label}
            </span>
          ))}
        </span>
      </figcaption>
      <div className="relative">
        <span className="absolute top-0 left-1 text-[11px] text-on-surface-variant tabular">{t("traffic.scale", { rate: formatRate(max) })}</span>
        <svg
          viewBox={`0 0 ${W} ${H}`}
          preserveAspectRatio="none"
          className="h-28 w-full overflow-visible"
          role="img"
          aria-label={`${t("traffic.chart")}${summary ? `: ${summary}` : ""}`}
        >
          {[0.25, 0.5, 0.75].map((f) => (
            <line key={f} x1="0" x2={W} y1={H * f} y2={H * f} stroke="var(--outline-variant)" strokeDasharray="3 5" vectorEffect="non-scaling-stroke" />
          ))}
          <line x1="0" x2={W} y1={H} y2={H} stroke="var(--outline-variant)" vectorEffect="non-scaling-stroke" />
          {series.map((s) => {
            const pts = seriesPoints(s.values, max);
            return (
              <g key={s.id} data-series={s.id} data-points={pts.length}>
                <path d={areaPath(pts)} fill={s.color} opacity="0.12" />
                <path d={linePath(pts)} fill="none" stroke={s.color} strokeWidth="2" strokeLinejoin="round" vectorEffect="non-scaling-stroke" />
              </g>
            );
          })}
        </svg>
      </div>
    </figure>
  );
}
