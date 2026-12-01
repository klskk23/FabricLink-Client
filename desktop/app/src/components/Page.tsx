import type { ReactNode } from "react";
import { cn } from "../lib/utils";

/** A scrolling page with a title row. */
export function Page({ title, actions, children, className }: { title: string; actions?: ReactNode; children: ReactNode; className?: string }) {
  return (
    <div className="h-full overflow-y-auto">
      <div className={cn("mx-auto flex max-w-3xl flex-col gap-4 px-6 pt-5 pb-8", className)}>
        <header className="flex min-h-10 items-center justify-between gap-4">
          <h1 className="text-[22px] font-semibold tracking-tight">{title}</h1>
          {actions}
        </header>
        {children}
      </div>
    </div>
  );
}
