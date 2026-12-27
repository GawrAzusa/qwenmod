import * as React from "react";

const WEB_AUTO_SCROLL_STORAGE_KEY = "rikkahub.web.autoScroll";
const WEB_PREFERENCE_CHANGE_EVENT = "rikkahub:web-preference-change";

function readAutoScroll(): boolean {
  if (typeof window === "undefined") return true;
  try {
    const stored = window.localStorage.getItem(WEB_AUTO_SCROLL_STORAGE_KEY);
    return stored === null ? true : stored !== "false";
  } catch {
    return true;
  }
}

function subscribeAutoScroll(listener: () => void) {
  if (typeof window === "undefined") return () => {};
  const handleStorage = (event: StorageEvent) => {
    if (event.key === null || event.key === WEB_AUTO_SCROLL_STORAGE_KEY) listener();
  };
  window.addEventListener("storage", handleStorage);
  window.addEventListener(WEB_PREFERENCE_CHANGE_EVENT, listener);
  return () => {
    window.removeEventListener("storage", handleStorage);
    window.removeEventListener(WEB_PREFERENCE_CHANGE_EVENT, listener);
  };
}

/**
 * Web UI 本地偏好：AI 回复时自动滚动，默认开启，保存在 localStorage。
 */
export function useWebAutoScroll(): [boolean, (enabled: boolean) => void] {
  const enabled = React.useSyncExternalStore(subscribeAutoScroll, readAutoScroll, () => true);
  const setEnabled = React.useCallback((value: boolean) => {
    if (typeof window === "undefined") return;
    try {
      window.localStorage.setItem(WEB_AUTO_SCROLL_STORAGE_KEY, String(value));
    } catch {
      // localStorage 不可用时仍允许当前页面切换
    }
    window.dispatchEvent(new Event(WEB_PREFERENCE_CHANGE_EVENT));
  }, []);
  return [enabled, setEnabled];
}