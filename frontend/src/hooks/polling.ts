type Visibility = Pick<Document, "visibilityState" | "addEventListener" | "removeEventListener">;

export function startPolling(
  poll: (signal: AbortSignal) => Promise<boolean | void>,
  intervalMs: number,
  visibility: Visibility = document,
) {
  const controller = new AbortController();
  const { signal } = controller;
  let timer: ReturnType<typeof setTimeout> | undefined;
  let running = false;
  let followUp = false;

  function clearTimer() {
    if (timer !== undefined) clearTimeout(timer);
    timer = undefined;
  }

  function schedule(delay: number) {
    clearTimer();
    if (signal.aborted || visibility.visibilityState !== "visible") return;
    timer = setTimeout(() => {
      timer = undefined;
      void tick();
    }, delay);
  }

  async function tick() {
    if (signal.aborted || running || visibility.visibilityState !== "visible") return;
    running = true;
    try {
      if ((await poll(signal)) === false) {
        stop();
      }
    } finally {
      running = false;
      const delay = followUp ? 0 : intervalMs;
      followUp = false;
      schedule(delay);
    }
  }

  function refresh(afterActive = false) {
    if (running) {
      followUp ||= afterActive;
      return;
    }
    schedule(0);
  }

  function onVisibilityChange() {
    if (visibility.visibilityState === "visible") refresh();
    else clearTimer();
  }

  function stop() {
    controller.abort();
    clearTimer();
    visibility.removeEventListener("visibilitychange", onVisibilityChange);
  }

  visibility.addEventListener("visibilitychange", onVisibilityChange);
  refresh();
  return { refresh, stop };
}
