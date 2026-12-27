import * as React from "react";

let searchOpen = false;
const listeners = new Set<() => void>();

function emit() {
  for (const listener of listeners) {
    listener();
  }
}

export function openConversationSearch() {
  if (searchOpen) return;
  searchOpen = true;
  emit();
}

export function setConversationSearchOpen(open: boolean) {
  if (searchOpen === open) return;
  searchOpen = open;
  emit();
}

function subscribe(listener: () => void) {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}

export function useConversationSearchOpen() {
  return React.useSyncExternalStore(
    subscribe,
    () => searchOpen,
    () => false,
  );
}