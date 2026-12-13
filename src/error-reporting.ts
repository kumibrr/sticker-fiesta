import * as Sentry from "@sentry/node";

export function startErrorReporting(dsn = process.env.GLITCHTIP_DSN): void {
  if (!dsn?.trim()) return;

  Sentry.init({
    dsn: dsn.trim(),
    environment: process.env.GLITCHTIP_ENVIRONMENT || "development",
    release: process.env.GLITCHTIP_RELEASE?.trim() || undefined,
    defaultIntegrations: false,
    enableOpenTelemetrySetup: false,
    integrations: [Sentry.onUncaughtExceptionIntegration()],
    tracesSampleRate: 0,
    sendClientReports: false,
    beforeSend: (event) => ({
      type: event.type,
      event_id: event.event_id,
      timestamp: event.timestamp,
      platform: event.platform,
      level: event.level,
      environment: event.environment,
      release: event.release,
      tags: event.tags?.component ? { component: event.tags.component } : undefined,
      exception: {
        values: event.exception?.values?.map(({ type, stacktrace, mechanism }) => ({
          type,
          value: "Unexpected error",
          stacktrace: stacktrace && {
            frames: stacktrace.frames?.map(({ filename, function: symbol, lineno, colno, in_app }) => ({
              filename, function: symbol, lineno, colno, in_app,
            })),
          },
          mechanism: mechanism && { type: mechanism.type, handled: mechanism.handled },
        })),
      },
    }),
  });
}

export function reportUnexpectedError(error: unknown, component: "web" | "startup" | "sync"): void {
  if (Sentry.isEnabled()) Sentry.captureException(error, { tags: { component } });
}

export async function flushErrorReporting(): Promise<void> {
  if (Sentry.isEnabled()) await Sentry.flush(2_000);
}
