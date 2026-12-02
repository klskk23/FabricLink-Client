// Small Material 3 style building blocks on top of Radix primitives.

import { useId, useState, type ComponentProps, type ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { cva, type VariantProps } from "class-variance-authority";
import { AlertDialog, Switch as RadixSwitch } from "radix-ui";
import { ChevronDown, LoaderCircle } from "lucide-react";
import { cn } from "../lib/utils";

export const buttonVariants = cva(
  "state-layer inline-flex shrink-0 items-center justify-center gap-2 rounded-full font-medium whitespace-nowrap transition-colors select-none disabled:cursor-not-allowed disabled:opacity-40 [&_svg]:size-[18px] [&_svg]:shrink-0",
  {
    variants: {
      variant: {
        filled: "bg-primary text-on-primary shadow-sm",
        tonal: "bg-secondary-container text-on-secondary-container",
        outlined: "border border-outline text-primary",
        text: "text-primary",
        danger: "bg-error text-on-error shadow-sm",
        success: "bg-success text-on-success shadow-sm",
      },
      size: {
        sm: "h-8 px-3 text-[13px]",
        md: "h-10 px-5 text-sm",
        lg: "h-12 min-w-36 px-7 text-[15px]",
      },
    },
    defaultVariants: { variant: "filled", size: "md" },
  },
);

export interface ButtonProps extends ComponentProps<"button">, VariantProps<typeof buttonVariants> {
  busy?: boolean;
}

export function Button({ className, variant, size, busy, children, type = "button", ...props }: ButtonProps) {
  return (
    <button type={type} className={cn(buttonVariants({ variant, size }), className)} aria-busy={busy || undefined} {...props}>
      {busy && <LoaderCircle className="animate-spin" aria-hidden="true" />}
      {children}
    </button>
  );
}

export function IconButton({ className, label, children, type = "button", ...props }: ComponentProps<"button"> & { label: string }) {
  return (
    <button
      type={type}
      aria-label={label}
      title={label}
      className={cn(
        "state-layer inline-flex size-9 shrink-0 items-center justify-center rounded-full text-on-surface-variant disabled:cursor-not-allowed disabled:opacity-40 [&_svg]:size-5",
        className,
      )}
      {...props}
    >
      {children}
    </button>
  );
}

export function Card({ className, ...props }: ComponentProps<"section">) {
  return <section className={cn("rounded-2xl bg-surface-container-low p-5", className)} {...props} />;
}

export function CardTitle({ className, children, ...props }: ComponentProps<"h2">) {
  return (
    <h2 className={cn("text-[15px] font-semibold tracking-[0.01em]", className)} {...props}>
      {children}
    </h2>
  );
}

const badgeVariants = cva("inline-flex items-center gap-1 rounded-full px-2 py-0.5 text-xs font-medium whitespace-nowrap [&_svg]:size-3.5", {
  variants: {
    tone: {
      neutral: "bg-surface-container-highest text-on-surface-variant",
      primary: "bg-primary-container text-on-primary-container",
      success: "bg-success-container text-on-success-container",
      warning: "bg-warning-container text-on-warning-container",
      error: "bg-error-container text-on-error-container",
    },
  },
  defaultVariants: { tone: "neutral" },
});

export function Badge({ className, tone, ...props }: ComponentProps<"span"> & VariantProps<typeof badgeVariants>) {
  return <span className={cn(badgeVariants({ tone }), className)} {...props} />;
}

/** Inline error text; announced when it appears. */
/**
 * A localised error; `title` is the technical detail (English, also written
 * to the app log), revealed on request for support.
 */
export function ErrorText({ children, className, title, id }: { children: ReactNode; className?: string; title?: string; id?: string }) {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  if (!children) return null;
  return (
    <div className={cn("text-[13px] text-error", className)}>
      <p>
        {/* Only the message is announced; the toggle is not part of it. */}
        <span id={id} role="alert">
          {children}
        </span>
        {title && (
          <button
            type="button"
            className="ml-2 text-xs text-on-surface-variant underline underline-offset-2 hover:text-on-surface"
            aria-expanded={open}
            onClick={() => setOpen(!open)}
          >
            {open ? t("errors.hideDetails") : t("errors.showDetails")}
          </button>
        )}
      </p>
      {open && title && (
        <div className="mt-1 rounded-md bg-surface-container px-2 py-1.5 text-xs text-on-surface-variant" data-testid="error-details">
          <p className="font-mono break-all whitespace-pre-wrap select-text">{title}</p>
        </div>
      )}
    </div>
  );
}

const inputClass =
  "h-10 w-full rounded-lg border border-outline bg-transparent px-3 text-sm text-on-surface placeholder:text-on-surface-variant/70 outline-none transition-colors focus:border-primary focus:ring-1 focus:ring-primary disabled:opacity-50 aria-[invalid=true]:border-error aria-[invalid=true]:ring-error";

export function Input({ className, ...props }: ComponentProps<"input">) {
  return <input className={cn(inputClass, className)} {...props} />;
}

/**
 * A drop-down. The system arrow is hidden (WebView2 draws it against the
 * edge, WebKit draws its own kind) and one chevron is drawn on every platform.
 */
export function Select({ className, ...props }: ComponentProps<"select">) {
  return (
    <div className={cn("relative", className)}>
      <select className={cn(inputClass, "appearance-none pr-10")} {...props} />
      <ChevronDown
        aria-hidden="true"
        data-testid="select-chevron"
        className="pointer-events-none absolute top-1/2 right-3 size-4 -translate-y-1/2 text-on-surface-variant"
      />
    </div>
  );
}

/** A labelled text field; `trailing` sits inside the field on the right. */
export function TextField({
  label,
  error,
  trailing,
  className,
  id,
  detail,
  ...props
}: ComponentProps<"input"> & { label: string; error?: string; detail?: string; trailing?: ReactNode }) {
  const auto = useId();
  const inputId = id ?? auto;
  const errId = `${inputId}-error`;
  return (
    <div className={cn("flex flex-col gap-1.5", className)}>
      <label htmlFor={inputId} className="text-[13px] font-medium text-on-surface-variant">
        {label}
      </label>
      <div className="relative">
        <Input
          id={inputId}
          aria-invalid={error ? true : undefined}
          aria-describedby={error ? errId : undefined}
          className={trailing ? "pr-11" : undefined}
          {...props}
        />
        {trailing && <div className="absolute inset-y-0 right-1 flex items-center">{trailing}</div>}
      </div>
      {error && (
        <ErrorText id={errId} title={detail}>
          {error}
        </ErrorText>
      )}
    </div>
  );
}

export function Switch({ className, ...props }: ComponentProps<typeof RadixSwitch.Root>) {
  return (
    <RadixSwitch.Root
      className={cn(
        "group relative inline-flex h-8 w-[52px] shrink-0 items-center rounded-full border-2 border-outline bg-surface-container-highest transition-colors disabled:opacity-40 data-[state=checked]:border-primary data-[state=checked]:bg-primary",
        className,
      )}
      {...props}
    >
      <RadixSwitch.Thumb className="block size-4 translate-x-[6px] rounded-full bg-outline transition-all group-data-[state=checked]:size-6 group-data-[state=checked]:translate-x-[22px] group-data-[state=checked]:bg-on-primary" />
    </RadixSwitch.Root>
  );
}

/** A confirmation dialog; `children` go between the description and the buttons. */
export function ConfirmDialog({
  open,
  onOpenChange,
  title,
  description,
  confirmLabel,
  cancelLabel,
  onConfirm,
  busy,
  error,
  confirmVariant = "danger",
  confirmDisabled,
  children,
}: {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  title: string;
  description?: string;
  confirmLabel: string;
  cancelLabel: string;
  onConfirm: () => void;
  busy?: boolean;
  error?: string;
  confirmVariant?: "danger" | "filled";
  confirmDisabled?: boolean;
  children?: ReactNode;
}) {
  return (
    <AlertDialog.Root open={open} onOpenChange={onOpenChange}>
      <AlertDialog.Portal>
        <AlertDialog.Overlay className="fixed inset-0 z-40 bg-[var(--scrim)]" />
        <AlertDialog.Content
          {...(description ? {} : { "aria-describedby": undefined })}
          className="fixed top-1/2 left-1/2 z-50 w-[min(420px,calc(100vw-48px))] -translate-x-1/2 -translate-y-1/2 rounded-[28px] bg-surface-container-high p-6 text-on-surface shadow-xl">
          <AlertDialog.Title className="text-lg font-semibold">{title}</AlertDialog.Title>
          {description && <AlertDialog.Description className="mt-3 text-sm text-on-surface-variant">{description}</AlertDialog.Description>}
          {children}
          {error && <ErrorText className="mt-3">{error}</ErrorText>}
          <div className="mt-6 flex justify-end gap-2">
            <AlertDialog.Cancel asChild>
              <Button variant="text" disabled={busy}>
                {cancelLabel}
              </Button>
            </AlertDialog.Cancel>
            <Button
              variant={confirmVariant}
              busy={busy}
              disabled={busy || confirmDisabled}
              onClick={(e) => {
                e.preventDefault();
                onConfirm();
              }}
            >
              {confirmLabel}
            </Button>
          </div>
        </AlertDialog.Content>
      </AlertDialog.Portal>
    </AlertDialog.Root>
  );
}

/** Label / value pair in a definition list. */
export function Detail({ label, children, mono }: { label: string; children: ReactNode; mono?: boolean }) {
  return (
    <div className="flex min-w-0 flex-col">
      <dt className="text-xs text-on-surface-variant">{label}</dt>
      <dd className={cn("truncate text-sm font-medium", mono && "font-mono tabular")}>{children}</dd>
    </div>
  );
}
