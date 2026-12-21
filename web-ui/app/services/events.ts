import { ApiError, sse } from "~/services/api";

/**
 * Multiplexed SSE client for `/api/events`.
 *
 * A single shared connection carries several event types (settings, conversation list
 * invalidation, ...). Consumers subscribe by event name; the connection is opened on the
 * first subscriber, reused by all, reconnected on drop, and closed when nobody listens.
 *
 * @see app/src/main/java/me/rerere/rikkahub/web/routes/EventsRoutes.kt
 */

export const EVENT_SETTINGS = "settings";
export const EVENT_CONVERSATION_LIST_INVALIDATE = "conversation_list_invalidate";
export const EVENT_FOLDERS = "folders";

type EventListener = (data: unknown) => void;

// MOD r25.3 (W3 / F-RWEB-22)：401 之后不再每秒重连（原来会反复派发「需要登录」把登录框清空），
// 登录成功后页面会整页 reload，重新建立连接；其余断线按指数退避重连。
const RECONNECT_BASE_DELAY_MS = 1000;
const RECONNECT_MAX_DELAY_MS = 15000;

const listeners = new Map<string, Set<EventListener>>();
let abortController: AbortController | null = null;
let running = false;
let reconnectTimer: ReturnType<typeof setTimeout> | null = null;
let reconnectAttempt = 0;
let lastErrorCode: number | null = null;

function hasListeners(): boolean {
  for (const set of listeners.values()) {
    if (set.size > 0) return true;
  }
  return false;
}

function dispatch(event: string, data: unknown) {
  const set = listeners.get(event);
  if (!set) return;
  for (const listener of set) {
    try {
      listener(data);
    } catch (error) {
      console.error(`Events listener for "${event}" failed:`, error);
    }
  }
}

function scheduleReconnect() {
  if (reconnectTimer !== null) return;
  const delay = Math.min(
    RECONNECT_BASE_DELAY_MS * 2 ** reconnectAttempt,
    RECONNECT_MAX_DELAY_MS,
  );
  reconnectAttempt += 1;
  reconnectTimer = setTimeout(() => {
    reconnectTimer = null;
    startConnection();
  }, delay);
}

function startConnection() {
  if (running || !hasListeners()) return;
  running = true;
  lastErrorCode = null;

  const controller = new AbortController();
  abortController = controller;

  void sse<unknown>(
    "events",
    {
      onOpen: () => {
        reconnectAttempt = 0;
      },
      onMessage: ({ event, data }) => {
        dispatch(event, data);
      },
      onError: (error) => {
        lastErrorCode = error instanceof ApiError ? error.code : null;
        console.error("Events SSE error:", error);
      },
      onClose: () => {
        running = false;
        if (abortController === controller) {
          abortController = null;
        }
        // Reconnect on unexpected drop while listeners remain; skip intentional aborts.
        // 401 表示需要重新登录：等用户登录（页面 reload）后再连，不再自动重试。
        // 401/403 表示需要重新登录（403 = 服务端开了认证但没设密码）；406 是旧版服务端在
        // SSE 请求上认证失败时被内容协商吞掉状态码的写法。都等用户登录（页面 reload）后再连。
        const authFailed =
          lastErrorCode === 401 || lastErrorCode === 403 || lastErrorCode === 406;
        if (!controller.signal.aborted && hasListeners() && !authFailed) {
          scheduleReconnect();
        }
      },
    },
    { signal: controller.signal },
  );
}

function stopIfIdle() {
  if (hasListeners()) return;
  if (reconnectTimer !== null) {
    clearTimeout(reconnectTimer);
    reconnectTimer = null;
  }
  abortController?.abort();
  abortController = null;
  running = false;
  reconnectAttempt = 0;
}

/**
 * Subscribe to a single event type on the shared `/api/events` connection.
 * Returns an unsubscribe function.
 */
export function subscribeToEvent<T>(eventType: string, listener: (data: T) => void): () => void {
  let set = listeners.get(eventType);
  if (!set) {
    set = new Set();
    listeners.set(eventType, set);
  }
  const wrapped = listener as EventListener;
  set.add(wrapped);
  startConnection();

  return () => {
    set.delete(wrapped);
    stopIfIdle();
  };
}
