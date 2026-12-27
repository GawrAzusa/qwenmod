import * as React from "react";

import { useNavigate, useParams } from "react-router";

import {
  ConversationQuickJump,
  getConversationMessageAnchorId,
} from "~/components/conversation-quick-jump";
import { ConversationSidebar } from "~/components/conversation-sidebar";
import {
  Conversation,
  ConversationContent,
  ConversationEmptyState,
  ConversationScrollButton,
} from "~/components/extended/conversation";
import { ChatInput } from "~/components/input/chat-input";
import { ChatMessage } from "~/components/message/chat-message";
import { ChatMessageAvatarRow } from "~/components/message/chat-message-avatar-row";
import { MessageParts } from "~/components/message/message-part";
import { Button } from "~/components/ui/button";
import { Drawer, DrawerContent } from "~/components/ui/drawer";
import { ResizableHandle, ResizablePanel, ResizablePanelGroup } from "~/components/ui/resizable";
import { TypingIndicator } from "~/components/ui/typing-indicator";
import { SidebarInset, SidebarProvider, SidebarTrigger } from "~/components/ui/sidebar";
import { useIsMobile } from "~/hooks/use-mobile";
import { toConversationSummaryUpdate, useConversationList } from "~/hooks/use-conversation-list";
import { useCurrentAssistant } from "~/hooks/use-current-assistant";
import { useFolders } from "~/hooks/use-folders";
import { useCurrentModel } from "~/hooks/use-current-model";
import { getAssistantDisplayName, getModelDisplayName } from "~/lib/display";
import { convertConversationToMarkdown, downloadMarkdown } from "~/lib/export-markdown";
import { cn } from "~/lib/utils";
import api, { sse } from "~/services/api";
import { useChatInputStore, useAppStore } from "~/stores";
import { WorkbenchHost } from "~/components/workbench/workbench-host";
import {
  useWorkbench,
  useWorkbenchController,
  WorkbenchProvider,
} from "~/components/workbench/workbench-context";
import {
  type ConversationDto,
  type MessageNodeDto,
  type MessageDto,
  type ConversationNodeUpdateEventDto,
  type ConversationErrorEventDto,
  type ConversationSnapshotEventDto,
  type ProviderModel,
  type Settings,
  type UIMessagePart,
  isNoticeOnly,
} from "~/types";
import { LoaderCircle, MessageSquare } from "lucide-react";
import { useStickToBottom, type StickToBottomInstance } from "use-stick-to-bottom";
import Logo from "~/components/logo";
import type { PanelImperativeHandle } from "react-resizable-panels";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

// 长会话首屏只挂载最近一部分消息，避免一次性解析/布局几 MB 的 Markdown 与工具块
const INITIAL_VISIBLE_MESSAGES = 30;
const LOAD_MORE_STEP = 30;
import { v4 as uuidv4 } from "uuid";
import i18n from "~/i18n";

type ConversationStreamEvent =
  | ConversationSnapshotEventDto
  | ConversationNodeUpdateEventDto
  | ConversationErrorEventDto;

interface SelectedNodeMessage {
  node: MessageNodeDto;
  message: MessageNodeDto["messages"][number];
}
type ConversationSummaryUpdater = (update: ReturnType<typeof toConversationSummaryUpdate>) => void;

const EDIT_DRAFT_ATTACHMENT_MARK = "__from_message_attachment";
const EDIT_DRAFT_SOURCE_INDEX = "__from_message_source_index";
const EMPTY_INPUT_ATTACHMENTS: UIMessagePart[] = [];
const EMPTY_SUGGESTIONS: string[] = [];

interface EditDraft {
  text: string;
  attachments: UIMessagePart[];
  sourceParts: UIMessagePart[];
  textPartIndex: number | null;
}

interface PendingUserMessage {
  id: string;
  conversationId: string;
  parts: UIMessagePart[];
  createdAt: string;
  /** 发送前该会话已有消息数，用于在服务端消息到达后替换本地待发送气泡 */
  baselineNodeCount: number;
}

interface EditingSession {
  messageId: string;
  sourceParts: UIMessagePart[];
  textPartIndex: number | null;
}

function createHomeDraftId() {
  return `home-${uuidv4()}`;
}

function truncatePreviewText(value: string, maxLength = 48): string {
  if (value.length <= maxLength) {
    return value;
  }

  return `${value.slice(0, maxLength)}...`;
}

function getQuickJumpPreview(
  message: MessageDto,
  t: (key: string, options?: Record<string, unknown>) => string,
): string {
  const textPreview = message.parts
    .filter((part): part is Extract<UIMessagePart, { type: "text" }> => part.type === "text")
    .map((part) => part.text.trim())
    .find((text) => text.length > 0);

  if (textPreview) {
    return truncatePreviewText(textPreview.replace(/\s+/g, " "));
  }

  const fallbackPart = message.parts.find(Boolean);
  if (!fallbackPart) return t("conversations.preview.empty_message");

  switch (fallbackPart.type) {
    case "notice":
      return truncatePreviewText(fallbackPart.title.trim());
    case "image":
      return t("conversations.preview.image");
    case "video":
      return t("conversations.preview.video");
    case "audio":
      return t("conversations.preview.audio");
    case "document":
      return fallbackPart.fileName.trim().length > 0
        ? t("conversations.preview.document_with_name", {
            name: truncatePreviewText(fallbackPart.fileName.trim(), 32),
          })
        : t("conversations.preview.document");
    case "reasoning":
      return fallbackPart.reasoning.trim().length > 0
        ? truncatePreviewText(fallbackPart.reasoning.trim().replace(/\s+/g, " "))
        : t("conversations.preview.thinking");
    case "tool":
      return fallbackPart.toolName.trim().length > 0
        ? t("conversations.preview.tool_with_name", {
            name: truncatePreviewText(fallbackPart.toolName.trim(), 32),
          })
        : t("conversations.preview.tool_call");
    case "text":
      return t("conversations.preview.empty_message");
  }
}

function isAttachmentPart(
  part: UIMessagePart,
): part is Extract<UIMessagePart, { type: "image" | "video" | "audio" | "document" }> {
  return (
    part.type === "image" ||
    part.type === "video" ||
    part.type === "audio" ||
    part.type === "document"
  );
}

function getLastTextPartIndex(parts: UIMessagePart[]): number | null {
  for (let index = parts.length - 1; index >= 0; index -= 1) {
    if (parts[index]?.type === "text") {
      return index;
    }
  }

  return null;
}

function getDraftSourceIndex(part: UIMessagePart): number | null {
  const value = part.metadata?.[EDIT_DRAFT_SOURCE_INDEX];
  return typeof value === "number" ? value : null;
}

function toEditDraft(message: MessageDto): EditDraft | null {
  const textPartIndex = getLastTextPartIndex(message.parts);
  const text =
    textPartIndex !== null && message.parts[textPartIndex]?.type === "text"
      ? message.parts[textPartIndex].text
      : "";

  const attachments = message.parts.flatMap((part, index) => {
    if (!isAttachmentPart(part)) return [];

    return [
      {
        ...part,
        metadata: {
          ...part.metadata,
          [EDIT_DRAFT_ATTACHMENT_MARK]: true,
          [EDIT_DRAFT_SOURCE_INDEX]: index,
        },
      },
    ];
  });

  if (text.trim().length === 0 && attachments.length === 0) {
    return null;
  }

  return {
    text,
    attachments,
    sourceParts: message.parts,
    textPartIndex,
  };
}

function shouldDeleteAttachmentFileOnRemove(part: UIMessagePart): boolean {
  if (!part.metadata) return true;

  return part.metadata[EDIT_DRAFT_ATTACHMENT_MARK] !== true;
}

function stripEditDraftMetadata(parts: UIMessagePart[]): UIMessagePart[] {
  return parts.map((part) => {
    if (!part.metadata) {
      return part;
    }

    const hasEditMark =
      EDIT_DRAFT_ATTACHMENT_MARK in part.metadata || EDIT_DRAFT_SOURCE_INDEX in part.metadata;
    if (!hasEditMark) {
      return part;
    }

    const nextMetadata = { ...part.metadata };
    delete nextMetadata[EDIT_DRAFT_ATTACHMENT_MARK];
    delete nextMetadata[EDIT_DRAFT_SOURCE_INDEX];

    return {
      ...part,
      metadata: Object.keys(nextMetadata).length > 0 ? nextMetadata : undefined,
    };
  });
}

function buildEditedParts(session: EditingSession, draftParts: UIMessagePart[]): UIMessagePart[] {
  const textPart = draftParts.find(
    (part): part is Extract<UIMessagePart, { type: "text" }> => part.type === "text",
  );
  const editedText = textPart?.text ?? "";

  const retainedAttachmentIndexes = new Set<number>();
  const appendedAttachments: UIMessagePart[] = [];

  draftParts.forEach((part) => {
    if (!isAttachmentPart(part)) return;

    if (part.metadata?.[EDIT_DRAFT_ATTACHMENT_MARK] === true) {
      const sourceIndex = getDraftSourceIndex(part);
      if (sourceIndex !== null) {
        retainedAttachmentIndexes.add(sourceIndex);
      }
      return;
    }

    appendedAttachments.push(part);
  });

  const preservedParts: UIMessagePart[] = [];

  session.sourceParts.forEach((part, index) => {
    if (session.textPartIndex !== null && index === session.textPartIndex && part.type === "text") {
      preservedParts.push({ ...part, text: editedText });
      return;
    }

    if (isAttachmentPart(part)) {
      if (retainedAttachmentIndexes.has(index)) {
        preservedParts.push(part);
      }
      return;
    }

    preservedParts.push(part);
  });

  if (session.textPartIndex === null && textPart && textPart.text.trim().length > 0) {
    return [textPart, ...preservedParts, ...appendedAttachments];
  }

  return [...preservedParts, ...appendedAttachments];
}

function applyNodeUpdate(
  conversation: ConversationDto,
  event: ConversationNodeUpdateEventDto,
): ConversationDto {
  if (conversation.id !== event.conversationId) {
    return conversation;
  }

  const nextNodes = [...conversation.messages];
  const indexById = nextNodes.findIndex((node) => node.id === event.nodeId);
  const targetIndex = indexById >= 0 ? indexById : event.nodeIndex;

  if (targetIndex < 0) {
    return conversation;
  }

  if (targetIndex < nextNodes.length) {
    nextNodes[targetIndex] = event.node;
  } else if (targetIndex === nextNodes.length) {
    nextNodes.push(event.node);
  } else {
    return conversation;
  }

  return {
    ...conversation,
    messages: nextNodes,
    updateAt: event.updateAt,
    isGenerating: event.isGenerating,
  };
}

const PendingUserMessageView = React.memo(({ pending }: { pending: PendingUserMessage }) => {
  const { t } = useTranslation("page");
  const message = React.useMemo<MessageDto>(
    () => ({
      id: pending.id,
      role: "USER",
      parts: pending.parts,
      createdAt: pending.createdAt,
    }),
    [pending.createdAt, pending.id, pending.parts],
  );

  return (
    <div className="min-w-0" data-message-pending="true">
      <div className="flex flex-col gap-4">
        <div className="flex w-full flex-col gap-2">
          <ChatMessageAvatarRow message={message} hasMessageContent loading={false} />
          <div className="flex w-full justify-end">
            <div
              data-message-bubble
              className="flex max-w-[85%] flex-col gap-2 rounded-lg bg-muted px-4 py-3 text-sm opacity-80"
            >
              <MessageParts parts={pending.parts} loading={false} />
              <div className="flex items-center justify-end gap-1 text-[11px] text-muted-foreground">
                <LoaderCircle className="size-3 animate-spin" />
                <span>{t("conversations.pending.sending")}</span>
              </div>
            </div>
          </div>
        </div>
      </div>
    </div>
  );
});

function useConversationDetail(activeId: string | null, updateSummary: ConversationSummaryUpdater) {
  const { t } = useTranslation("page");
  const [detailState, setDetailState] = React.useState<{
    conversationId: string;
    conversation: ConversationDto;
  } | null>(null);
  const [detailLoadingState, setDetailLoading] = React.useState(false);
  const [detailErrorState, setDetailErrorState] = React.useState<{
    conversationId: string;
    message: string;
  } | null>(null);

  const resetDetail = React.useCallback(() => {
    setDetailState(null);
    setDetailErrorState(null);
    setDetailLoading(false);
  }, []);

  React.useEffect(() => {
    if (!activeId) {
      resetDetail();
      return;
    }

    let mounted = true;
    setDetailState(null);
    setDetailErrorState(null);
    setDetailLoading(true);

    const abortController = new AbortController();

    api
      .get<ConversationDto>(`conversations/${activeId}`)
      .then((data) => {
        if (!mounted) return;
        setDetailState({ conversationId: activeId, conversation: data });
        updateSummary(toConversationSummaryUpdate(data));
      })
      .catch((err: Error) => {
        if (!mounted) return;
        setDetailErrorState({
          conversationId: activeId,
          message: err.message || t("conversations.errors.load_detail_failed"),
        });
        setDetailState(null);
      })
      .finally(() => {
        if (!mounted) return;
        setDetailLoading(false);
      });

    void sse<ConversationStreamEvent>(
      `conversations/${activeId}/stream`,
      {
        onMessage: ({ event, data }) => {
          if (!mounted) return;

          if (event === "error" && data.type === "error") {
            toast.error(data.message);
            return;
          }

          if (event === "snapshot" && data.type === "snapshot") {
            useAppStore.getState().setClockOffset(data.serverTime);
            setDetailState({ conversationId: activeId, conversation: data.conversation });
            updateSummary(toConversationSummaryUpdate(data.conversation));
            setDetailErrorState(null);
            setDetailLoading(false);
            return;
          }

          if (event !== "node_update" || data.type !== "node_update") return;

          useAppStore.getState().setClockOffset(data.serverTime);
          setDetailState((prev) => {
            if (!prev || prev.conversationId !== activeId) return prev;
            const next = applyNodeUpdate(prev.conversation, data);
            if (next === prev.conversation) return prev;
            if (prev.conversation.isGenerating !== next.isGenerating) {
              updateSummary(toConversationSummaryUpdate(next));
            }
            return { conversationId: prev.conversationId, conversation: next };
          });
          setDetailErrorState(null);
          setDetailLoading(false);
        },
        onError: (streamError) => {
          if (!mounted) return;
          console.error("Conversation detail SSE error:", streamError);
        },
      },
      { signal: abortController.signal },
    );

    return () => {
      mounted = false;
      abortController.abort();
    };
  }, [activeId, resetDetail, t, updateSummary]);

  const detail =
    activeId && detailState?.conversationId === activeId ? detailState.conversation : null;
  const detailError =
    activeId && detailErrorState?.conversationId === activeId ? detailErrorState.message : null;
  const detailLoading = Boolean(activeId) && !detailError && (detailLoadingState || !detail);

  const selectedNodeMessages = React.useMemo<SelectedNodeMessage[]>(() => {
    if (!detail) return [];
    return detail.messages.map((node) => ({
      node,
      message: node.messages[node.selectIndex] ?? node.messages[0],
    }));
  }, [detail]);

  return {
    detail,
    detailLoading,
    detailError,
    selectedNodeMessages,
    resetDetail,
  };
}

function useDraftInputController({
  activeId,
  setActiveId,
  activeNodeCount,
  isHomeRoute,
  homeDraftId,
  setHomeDraftId,
  folderId,
  navigate,
  refreshList,
}: {
  activeId: string | null;
  setActiveId: React.Dispatch<React.SetStateAction<string | null>>;
  activeNodeCount: number;
  isHomeRoute: boolean;
  homeDraftId: string;
  folderId: string | null;
  setHomeDraftId: React.Dispatch<React.SetStateAction<string>>;
  navigate: ReturnType<typeof useNavigate>;
  refreshList: () => void;
}) {
  const draftKey = activeId ?? (isHomeRoute ? homeDraftId : null);
  const draft = useChatInputStore(
    React.useCallback((state) => (draftKey ? state.drafts[draftKey] : undefined), [draftKey]),
  );

  const setDraftText = useChatInputStore((state) => state.setText);
  const addDraftParts = useChatInputStore((state) => state.addParts);
  const removeDraftPart = useChatInputStore((state) => state.removePartAt);
  const getSubmitParts = useChatInputStore((state) => state.getSubmitParts);
  const clearDraft = useChatInputStore((state) => state.clearDraft);

  const inputText = draft?.text ?? "";
  const inputAttachments = draft?.parts ?? EMPTY_INPUT_ATTACHMENTS;

  const [pendingMessages, setPendingMessages] = React.useState<PendingUserMessage[]>([]);
  const pendingTimersRef = React.useRef<Map<string, ReturnType<typeof setTimeout>>>(new Map());

  const removePendingMessage = React.useCallback((id: string) => {
    const timer = pendingTimersRef.current.get(id);
    if (timer) {
      clearTimeout(timer);
      pendingTimersRef.current.delete(id);
    }
    setPendingMessages((prev) => prev.filter((item) => item.id !== id));
  }, []);

  const schedulePendingCleanup = React.useCallback(
    (id: string) => {
      if (pendingTimersRef.current.has(id)) return;
      const timer = setTimeout(() => {
        pendingTimersRef.current.delete(id);
        setPendingMessages((prev) => prev.filter((item) => item.id !== id));
      }, 5000);
      pendingTimersRef.current.set(id, timer);
    },
    [],
  );

  React.useEffect(() => {
    const timers = pendingTimersRef.current;
    return () => {
      timers.forEach((timer) => clearTimeout(timer));
      timers.clear();
    };
  }, []);

  const handleInputTextChange = React.useCallback(
    (text: string) => {
      if (!draftKey) return;
      setDraftText(draftKey, text);
    },
    [draftKey, setDraftText],
  );

  const handleAddInputParts = React.useCallback(
    (parts: UIMessagePart[]) => {
      if (!draftKey || parts.length === 0) return;
      addDraftParts(draftKey, parts);
    },
    [addDraftParts, draftKey],
  );

  const handleRemoveInputPart = React.useCallback(
    (index: number) => {
      if (!draftKey) return;
      removeDraftPart(draftKey, index);
    },
    [draftKey, removeDraftPart],
  );

  const handleSubmit = React.useCallback(async () => {
    if (!draftKey) return;

    const parts = getSubmitParts(draftKey);
    if (parts.length === 0) return;

    const originalText = inputText;
    const originalParts = inputAttachments;
    const pendingId = `pending-${uuidv4()}`;
    const createdAt = new Date().toISOString();

    const restoreDraft = () => {
      const currentDraft = useChatInputStore.getState().drafts[draftKey];
      const currentText = currentDraft?.text ?? "";
      const currentParts = currentDraft?.parts ?? [];
      if (currentText.length === 0 && currentParts.length === 0) {
        clearDraft(draftKey);
        setDraftText(draftKey, originalText);
        addDraftParts(draftKey, originalParts);
        return;
      }
      // 发送失败时用户可能又输入了新内容，保留新内容并把原草稿接回前面
      setDraftText(
        draftKey,
        originalText && currentText ? `${originalText}\n${currentText}` : originalText || currentText,
      );
      addDraftParts(draftKey, originalParts);
    };

    const addPending = (conversationId: string) => {
      setPendingMessages((prev) => [
        ...prev,
        {
          id: pendingId,
          conversationId,
          parts,
          createdAt,
          baselineNodeCount: activeNodeCount,
        },
      ]);
    };

    if (activeId) {
      clearDraft(draftKey);
      addPending(activeId);
      try {
        await api.post<{ status: string }>(`conversations/${activeId}/messages`, { parts });
      } catch (error) {
        removePendingMessage(pendingId);
        restoreDraft();
        throw error;
      }
      schedulePendingCleanup(pendingId);
      return;
    }

    const conversationId = uuidv4();
    clearDraft(draftKey);
    addPending(conversationId);
    try {
      await api.post<{ status: string }>(`conversations/${conversationId}/messages`, {
        parts,
        folderId,
      });
    } catch (error) {
      removePendingMessage(pendingId);
      restoreDraft();
      throw error;
    }
    schedulePendingCleanup(pendingId);
    setHomeDraftId(createHomeDraftId());
    setActiveId(conversationId);
    navigate(`/c/${conversationId}`);
    refreshList();
  }, [
    activeId,
    activeNodeCount,
    addDraftParts,
    clearDraft,
    draftKey,
    folderId,
    getSubmitParts,
    inputAttachments,
    inputText,
    navigate,
    refreshList,
    removePendingMessage,
    schedulePendingCleanup,
    setActiveId,
    setDraftText,
    setHomeDraftId,
  ]);

  const replaceDraft = React.useCallback(
    (text: string, parts: UIMessagePart[]) => {
      if (!draftKey) return;
      clearDraft(draftKey);
      setDraftText(draftKey, text);
      addDraftParts(draftKey, parts);
    },
    [addDraftParts, clearDraft, draftKey, setDraftText],
  );

  const clearCurrentDraft = React.useCallback(() => {
    if (!draftKey) return;
    clearDraft(draftKey);
  }, [clearDraft, draftKey]);

  const getCurrentSubmitParts = React.useCallback(() => {
    if (!draftKey) return [];
    return getSubmitParts(draftKey);
  }, [draftKey, getSubmitParts]);

  return {
    draftKey,
    inputText,
    inputAttachments,
    handleInputTextChange,
    handleAddInputParts,
    handleRemoveInputPart,
    handleSubmit,
    pendingMessages,
    removePendingMessage,
    replaceDraft,
    clearCurrentDraft,
    getCurrentSubmitParts,
  };
}

const ConversationTimeline = React.memo(
  ({
    activeId,
    isHomeRoute,
    detailLoading,
    detailError,
    selectedNodeMessages,
    isGenerating,
    settings,
    conversationAssistantId,
    scrollInstance,
    pendingMessages,
    isAtBottom,
    contentClassName,
    onEdit,
    onDelete,
    onFork,
    onRegenerate,
    onSelectBranch,
    onToolApproval,
  }: {
    activeId: string | null;
    isHomeRoute: boolean;
    detailLoading: boolean;
    detailError: string | null;
    selectedNodeMessages: SelectedNodeMessage[];
    isGenerating: boolean;
    settings: Settings | null;
    conversationAssistantId: string | null;
    scrollInstance: StickToBottomInstance;
    pendingMessages: PendingUserMessage[];
    isAtBottom: boolean;
    contentClassName?: string;
    onEdit: (message: MessageDto) => void | Promise<void>;
    onDelete: (messageId: string) => Promise<void>;
    onFork: (messageId: string) => Promise<void>;
    onRegenerate: (messageId: string) => Promise<void>;
    onSelectBranch: (nodeId: string, selectIndex: number) => Promise<void>;
    onToolApproval: (
      toolCallId: string,
      approved: boolean,
      reason: string,
      answer?: string,
    ) => Promise<void>;
  }) => {
    const { t } = useTranslation("page");
    const {
      scrollRef: conversationScrollRef,
      scrollToBottom: scrollConversationToBottom,
    } = scrollInstance;
    const canQuickJump =
      Boolean(activeId) && !detailLoading && !detailError && selectedNodeMessages.length > 1;
    const [visibleCount, setVisibleCount] = React.useState(INITIAL_VISIBLE_MESSAGES);
    const [pendingJumpId, setPendingJumpId] = React.useState<string | null>(null);
    const [hasNewContent, setHasNewContent] = React.useState(false);
    const initializedConversationRef = React.useRef<string | null>(null);
    const previousPendingCountRef = React.useRef(0);
    const isAtBottomRef = React.useRef(isAtBottom);
    isAtBottomRef.current = isAtBottom;

    const activePendingMessages = React.useMemo(
      () => pendingMessages.filter((pending) => pending.conversationId === activeId),
      [activeId, pendingMessages],
    );
    const visiblePendingMessages = React.useMemo(
      () =>
        activePendingMessages.filter(
          (pending) => selectedNodeMessages.length <= pending.baselineNodeCount,
        ),
      [activePendingMessages, selectedNodeMessages.length],
    );

    const lastMessage = selectedNodeMessages[selectedNodeMessages.length - 1]?.message;
    const lastMessagePartSignature = lastMessage
      ? lastMessage.parts
          .map((part) => {
            if (part.type === "text") return `t${part.text.length}`;
            if (part.type === "reasoning") return `r${part.reasoning.length}`;
            return part.type;
          })
          .join(",")
      : "";
    const contentKey = `${selectedNodeMessages.length}:${lastMessage?.id ?? ""}:${lastMessagePartSignature}:${isGenerating ? 1 : 0}`;
    const lastContentKeyRef = React.useRef(contentKey);

    React.useEffect(() => {
      setVisibleCount(INITIAL_VISIBLE_MESSAGES);
      setPendingJumpId(null);
      setHasNewContent(false);
      initializedConversationRef.current = null;
      const scrollElement = conversationScrollRef.current;
      if (scrollElement) {
        scrollElement.scrollTop = 0;
      }
    }, [activeId, conversationScrollRef]);

    React.useEffect(() => {
      if (!activeId || detailLoading || detailError) return;
      if (initializedConversationRef.current === activeId) return;
      if (selectedNodeMessages.length === 0 && visiblePendingMessages.length === 0) return;
      initializedConversationRef.current = activeId;
      let secondFrame = 0;
      const firstFrame = requestAnimationFrame(() => {
        secondFrame = requestAnimationFrame(() => {
          void scrollConversationToBottom({ animation: "instant", ignoreEscapes: true });
        });
      });
      return () => {
        cancelAnimationFrame(firstFrame);
        if (secondFrame) cancelAnimationFrame(secondFrame);
      };
    }, [
      activeId,
      detailError,
      detailLoading,
      scrollConversationToBottom,
      selectedNodeMessages.length,
      visiblePendingMessages.length,
    ]);

    React.useEffect(() => {
      const previousCount = previousPendingCountRef.current;
      previousPendingCountRef.current = activePendingMessages.length;
      if (!activeId || activePendingMessages.length <= previousCount) return;
      const frame = requestAnimationFrame(() => {
        void scrollConversationToBottom({ animation: "instant", ignoreEscapes: true });
      });
      return () => cancelAnimationFrame(frame);
    }, [activeId, activePendingMessages.length, scrollConversationToBottom]);

    React.useEffect(() => {
      if (lastContentKeyRef.current === contentKey) return;
      lastContentKeyRef.current = contentKey;
      if (!activeId || detailLoading || detailError) return;
      if (isAtBottomRef.current) return;
      if (isGenerating || selectedNodeMessages.length > 0) {
        setHasNewContent(true);
      }
    }, [activeId, contentKey, detailError, detailLoading, isGenerating, selectedNodeMessages.length]);

    React.useEffect(() => {
      if (isAtBottom) {
        setHasNewContent(false);
      }
    }, [isAtBottom]);

    const hiddenMessageCount = Math.max(0, selectedNodeMessages.length - visibleCount);
    const visibleStartIndex = hiddenMessageCount;
    const visibleNodeMessages = selectedNodeMessages.slice(visibleStartIndex);

    React.useEffect(() => {
      if (!pendingJumpId) return;
      const anchor = document.getElementById(getConversationMessageAnchorId(pendingJumpId));
      if (!anchor) return;
      anchor.scrollIntoView({ behavior: "smooth", block: "start" });
      setPendingJumpId(null);
    }, [pendingJumpId, visibleCount, selectedNodeMessages]);

    const handleLoadEarlier = React.useCallback(() => {
      const scrollElement = conversationScrollRef.current;
      const previousHeight = scrollElement?.scrollHeight ?? 0;
      const previousTop = scrollElement?.scrollTop ?? 0;
      setVisibleCount((count) =>
        Math.min(selectedNodeMessages.length, count + LOAD_MORE_STEP),
      );
      // 在下一帧内容渲染完成后，用高度差把原阅读位置接回来，避免被新插入的历史消息顶走
      requestAnimationFrame(() => {
        requestAnimationFrame(() => {
          const nextScrollElement = conversationScrollRef.current;
          if (!nextScrollElement) return;
          const addedHeight = nextScrollElement.scrollHeight - previousHeight;
          nextScrollElement.scrollTop = previousTop + addedHeight;
        });
      });
    }, [conversationScrollRef, selectedNodeMessages.length]);

    const handleQuickJump = React.useCallback(
      (messageId: string) => {
        const index = selectedNodeMessages.findIndex((item) => item.message.id === messageId);
        if (index < 0) return;
        // 先展开到目标消息附近，等这一帧渲染出锚点后再滚动
        setVisibleCount((count) =>
          Math.max(count, selectedNodeMessages.length - index + 4, INITIAL_VISIBLE_MESSAGES),
        );
        setPendingJumpId(messageId);
      },
      [selectedNodeMessages],
    );

    const assistant = React.useMemo(() => {
      if (!settings || !conversationAssistantId) return null;
      return settings.assistants.find((item) => item.id === conversationAssistantId) ?? null;
    }, [conversationAssistantId, settings]);
    const modelById = React.useMemo(() => {
      const map = new Map<string, ProviderModel>();
      if (!settings) return map;

      for (const provider of settings.providers) {
        for (const model of provider.models) {
          if (!map.has(model.id)) {
            map.set(model.id, model);
          }
        }
      }

      return map;
    }, [settings]);

    return (
      <Conversation className="flex-1 min-h-0" instance={scrollInstance}>
        <ConversationContent
          className={cn("mx-auto w-full max-w-3xl gap-4 px-4 py-6", contentClassName)}
        >
          {!activeId && !isHomeRoute && (
            <ConversationEmptyState
              icon={<MessageSquare className="size-10" />}
              title={t("conversations.empty_state.select_title")}
              description={t("conversations.empty_state.select_description")}
            />
          )}
          {activeId && detailLoading && visiblePendingMessages.length === 0 && (
            <ConversationEmptyState
              title={t("conversations.empty_state.loading_title")}
              description={t("conversations.empty_state.loading_description")}
            />
          )}
          {activeId && detailError && (
            <ConversationEmptyState
              title={t("conversations.empty_state.error_title")}
              description={detailError}
            />
          )}
          {!detailLoading &&
            !detailError &&
            activeId &&
            selectedNodeMessages.length === 0 &&
            visiblePendingMessages.length === 0 && (
              <ConversationEmptyState
                icon={<MessageSquare className="size-10" />}
                title={t("conversations.empty_state.no_message_title")}
                description={t("conversations.empty_state.no_message_description")}
              />
            )}
          {!detailLoading && !detailError && activeId && hiddenMessageCount > 0 && (
            <div className="flex justify-center">
              <Button onClick={handleLoadEarlier} size="sm" type="button" variant="outline">
                {t("conversations.load_earlier", {
                  count: Math.min(hiddenMessageCount, LOAD_MORE_STEP),
                })}
              </Button>
            </div>
          )}
          {!detailLoading &&
            !detailError &&
            activeId &&
            visibleNodeMessages.map(({ node, message }, visibleIndex) => {
              const index = visibleStartIndex + visibleIndex;
              const model = message.modelId ? (modelById.get(message.modelId) ?? null) : null;

              return (
                <div
                  key={message.id}
                  id={getConversationMessageAnchorId(message.id)}
                  className="min-w-0 scroll-mt-24"
                >
                  <ChatMessage
                    node={node}
                    message={message}
                    loading={isGenerating && index === selectedNodeMessages.length - 1}
                    isLastMessage={index === selectedNodeMessages.length - 1}
                    assistant={assistant}
                    model={model}
                    onEdit={onEdit}
                    onDelete={onDelete}
                    onFork={onFork}
                    onRegenerate={onRegenerate}
                    onSelectBranch={onSelectBranch}
                    onToolApproval={onToolApproval}
                  />
                </div>
              );
            })}
          {activeId &&
            visiblePendingMessages.map((pending) => (
              <PendingUserMessageView key={pending.id} pending={pending} />
            ))}
          {!detailLoading && !detailError && activeId && isGenerating && (
            <div className="flex items-start py-2">
              <TypingIndicator className="px-1 py-2" />
            </div>
          )}
        </ConversationContent>

        {canQuickJump ? (
          <ConversationQuickJump
            items={selectedNodeMessages
              .filter(({ message }) => !isNoticeOnly(message))
              .map(({ message }) => ({
                id: message.id,
                role: message.role,
                preview: getQuickJumpPreview(message, t),
              }))}
            onJump={handleQuickJump}
          />
        ) : null}

        <ConversationScrollButton
          hasNewContent={hasNewContent}
          visible={
            Boolean(activeId) && !detailLoading && !detailError && selectedNodeMessages.length > 0
          }
        />
      </Conversation>
    );
  },
);

export function meta() {
  return [
    { title: i18n.t("page:conversations.meta.title") },
    {
      name: "description",
      content: i18n.t("page:conversations.meta.description"),
    },
  ];
}

export default function ConversationsPage() {
  const workbench = useWorkbenchController();

  return (
    <WorkbenchProvider value={workbench}>
      <ConversationsPageInner />
    </WorkbenchProvider>
  );
}

function ConversationsPageInner() {
  const { t } = useTranslation("page");
  const navigate = useNavigate();
  const { id: routeId } = useParams();
  const isHomeRoute = !routeId;
  const isMobile = useIsMobile();
  const { panel, closePanel } = useWorkbench();

  const { settings, assistants, currentAssistantId, currentAssistant } = useCurrentAssistant();
  const {
    folders,
    selectedFolderId,
    setSelectedFolderId,
    createFolder,
    renameFolder,
    deleteFolder,
    moveConversationToFolder,
  } = useFolders(currentAssistantId);
  const {
    conversations,
    activeId,
    setActiveId,
    loading,
    error,
    hasMore,
    loadMore,
    refreshList,
    updateConversationSummary,
  } = useConversationList({
    currentAssistantId,
    routeId,
    autoSelectFirst: !isHomeRoute,
    folderId: selectedFolderId,
  });

  const [homeDraftId, setHomeDraftId] = React.useState(() => createHomeDraftId());
  const [editingSession, setEditingSession] = React.useState<EditingSession | null>(null);

  const { detail, detailLoading, detailError, selectedNodeMessages, resetDetail } =
    useConversationDetail(activeId, updateConversationSummary);
  const { currentModel, currentProvider } = useCurrentModel(detail);
  const stickToBottom = useStickToBottom({ initial: "instant", resize: "instant" });
  const conversationScroll = React.useMemo<StickToBottomInstance>(
    () => stickToBottom,
    [
      stickToBottom.contentRef,
      stickToBottom.escapedFromLock,
      stickToBottom.isAtBottom,
      stickToBottom.isNearBottom,
      stickToBottom.scrollRef,
      stickToBottom.scrollToBottom,
      stickToBottom.state,
      stickToBottom.stopScroll,
    ],
  );

  const {
    draftKey,
    inputText,
    inputAttachments,
    handleInputTextChange,
    handleAddInputParts,
    handleRemoveInputPart,
    handleSubmit,
    pendingMessages,
    removePendingMessage,
    replaceDraft,
    clearCurrentDraft,
    getCurrentSubmitParts,
  } = useDraftInputController({
    activeId,
    setActiveId,
    activeNodeCount: selectedNodeMessages.length,
    isHomeRoute,
    homeDraftId,
    setHomeDraftId,
    folderId: selectedFolderId,
    navigate,
    refreshList,
  });

  React.useEffect(() => {
    if (!activeId) return;
    for (const pending of pendingMessages) {
      if (
        pending.conversationId === activeId &&
        selectedNodeMessages.length > pending.baselineNodeCount
      ) {
        removePendingMessage(pending.id);
      }
    }
  }, [activeId, pendingMessages, removePendingMessage, selectedNodeMessages.length]);

  const activeConversation = conversations.find((item) => item.id === activeId);
  const chatSuggestions = detail?.chatSuggestions ?? EMPTY_SUGGESTIONS;

  React.useEffect(() => {
    const base = t("conversations.meta.title");
    document.title = activeConversation?.title ? `${activeConversation.title} - ${base}` : base;
    return () => {
      document.title = base;
    };
  }, [activeConversation?.title, t]);
  const isNewChat = isHomeRoute && !activeId;
  const showSuggestions =
    Boolean(activeId) && !detailLoading && !detailError && chatSuggestions.length > 0;
  const displaySuggestions = showSuggestions ? chatSuggestions : EMPTY_SUGGESTIONS;

  const handleSelect = React.useCallback(
    (id: string) => {
      setActiveId(id);
      if (routeId !== id) {
        navigate(`/c/${id}`);
      }
    },
    [navigate, routeId, setActiveId],
  );

  React.useEffect(() => {
    setEditingSession(null);
  }, [activeId]);

  const handleAssistantChange = React.useCallback(
    async (assistantId: string) => {
      await api.post<{ status: string }>("settings/assistant", { assistantId });
      setActiveId(null);
      resetDetail();
      if (routeId) {
        navigate("/", { replace: true });
      }
      refreshList();
    },
    [navigate, refreshList, resetDetail, routeId, setActiveId],
  );

  const handleToolApproval = React.useCallback(
    async (toolCallId: string, approved: boolean, reason: string, answer?: string) => {
      if (!activeId) return;
      await api.post<{ status: string }>(`conversations/${activeId}/tool-approval`, {
        toolCallId,
        approved,
        reason,
        ...(answer != null ? { answer } : {}),
      });
    },
    [activeId],
  );

  const handleRegenerate = React.useCallback(
    async (messageId: string) => {
      if (!activeId) return;
      await api.post<{ status: string }>(`conversations/${activeId}/regenerate`, {
        messageId,
      });
    },
    [activeId],
  );

  const handleSelectBranch = React.useCallback(
    async (nodeId: string, selectIndex: number) => {
      if (!activeId) return;
      await api.post<{ status: string }>(`conversations/${activeId}/nodes/${nodeId}/select`, {
        selectIndex,
      });
    },
    [activeId],
  );

  const handleDeleteMessage = React.useCallback(
    async (messageId: string) => {
      if (!activeId) return;
      await api.delete<{ status: string }>(`conversations/${activeId}/messages/${messageId}`);
    },
    [activeId],
  );

  const handleForkMessage = React.useCallback(
    async (messageId: string) => {
      if (!activeId) return;
      const response = await api.post<{ conversationId: string }>(
        `conversations/${activeId}/fork`,
        {
          messageId,
        },
      );
      setActiveId(response.conversationId);
      navigate(`/c/${response.conversationId}`);
      refreshList();
    },
    [activeId, navigate, refreshList, setActiveId],
  );

  const handleStartEdit = React.useCallback(
    (message: MessageDto) => {
      if (!activeId || (message.role !== "USER" && message.role !== "ASSISTANT")) return;

      const draft = toEditDraft(message);
      if (!draft) return;

      setEditingSession({
        messageId: message.id,
        sourceParts: draft.sourceParts,
        textPartIndex: draft.textPartIndex,
      });
      replaceDraft(draft.text, draft.attachments);
    },
    [activeId, replaceDraft],
  );

  const handleCancelEdit = React.useCallback(() => {
    setEditingSession(null);
    clearCurrentDraft();
  }, [clearCurrentDraft]);

  const handleClickSuggestion = React.useCallback(
    (suggestion: string) => {
      if (editingSession) {
        setEditingSession(null);
      }
      handleInputTextChange(suggestion);
    },
    [editingSession, handleInputTextChange],
  );

  const handleSend = React.useCallback(async () => {
    if (!editingSession) {
      await handleSubmit();
      return;
    }

    if (!activeId) return;

    const draftParts = getCurrentSubmitParts();
    if (draftParts.length === 0) return;

    const nextParts = buildEditedParts(editingSession, draftParts);

    await api.post<{ status: string }>(
      `conversations/${activeId}/messages/${editingSession.messageId}/edit`,
      { parts: stripEditDraftMetadata(nextParts) },
    );

    setEditingSession(null);
    clearCurrentDraft();
  }, [activeId, clearCurrentDraft, editingSession, getCurrentSubmitParts, handleSubmit]);

  const handleTogglePinConversation = React.useCallback(
    async (conversationId: string) => {
      await api.post<{ status: string }>(`conversations/${conversationId}/pin`);
      refreshList();
    },
    [refreshList],
  );

  const handleRegenerateConversationTitle = React.useCallback(
    async (conversationId: string) => {
      await api.post<{ status: string }>(`conversations/${conversationId}/regenerate-title`);
      refreshList();
    },
    [refreshList],
  );

  const handleMoveConversation = React.useCallback(
    async (conversationId: string, assistantId: string) => {
      await api.post<{ status: string }>(`conversations/${conversationId}/move`, { assistantId });
      if (conversationId === activeId) {
        setActiveId(null);
        resetDetail();
        setHomeDraftId(createHomeDraftId());
        if (routeId === conversationId) {
          navigate("/", { replace: true });
        }
      }
      refreshList();
    },
    [activeId, navigate, refreshList, resetDetail, routeId, setActiveId],
  );

  const handleUpdateConversationTitle = React.useCallback(
    async (conversationId: string, title: string) => {
      await api.post<{ status: string }>(`conversations/${conversationId}/title`, { title });
      refreshList();
    },
    [refreshList],
  );

  const handleDeleteConversation = React.useCallback(
    async (conversationId: string) => {
      await api.delete<Record<string, never>>(`conversations/${conversationId}`, {
        parseJson: (raw) => (raw ? JSON.parse(raw) : {}),
      });
      if (conversationId === activeId) {
        setActiveId(null);
        resetDetail();
        setHomeDraftId(createHomeDraftId());
        if (routeId === conversationId) {
          navigate("/", { replace: true });
        }
      }
      refreshList();
    },
    [activeId, navigate, refreshList, resetDetail, routeId, setActiveId],
  );

  const handleSelectFolder = React.useCallback(
    (folderId: string | null) => {
      setSelectedFolderId(folderId);
    },
    [setSelectedFolderId],
  );

  const handleCreateFolder = React.useCallback(
    async (name: string) => {
      await createFolder(name);
    },
    [createFolder],
  );

  const handleRenameFolder = React.useCallback(
    async (id: string, name: string) => {
      await renameFolder(id, name);
    },
    [renameFolder],
  );

  const handleDeleteFolder = React.useCallback(
    async (id: string) => {
      await deleteFolder(id);
      refreshList();
    },
    [deleteFolder, refreshList],
  );

  const handleMoveConversationToFolder = React.useCallback(
    async (conversationId: string, folderId: string | null) => {
      await moveConversationToFolder(conversationId, folderId);
      refreshList();
    },
    [moveConversationToFolder, refreshList],
  );

  const handleCreateConversation = React.useCallback(() => {
    closePanel();
    setActiveId(null);
    resetDetail();
    setHomeDraftId(createHomeDraftId());

    if (routeId) {
      navigate("/");
    }
  }, [closePanel, navigate, resetDetail, routeId, setActiveId]);

  const handleStop = React.useCallback(async () => {
    if (!activeId) return;
    await api.post<{ status: string }>(`conversations/${activeId}/stop`);
  }, [activeId]);

  const hasWorkbenchPanel = Boolean(panel);
  const workbenchPanelRef = React.useRef<PanelImperativeHandle | null>(null);

  React.useEffect(() => {
    if (isMobile) return;

    const workbenchPanel = workbenchPanelRef.current;
    if (!workbenchPanel) return;

    if (hasWorkbenchPanel) {
      workbenchPanel.expand();
    } else {
      workbenchPanel.collapse();
    }
  }, [hasWorkbenchPanel, isMobile]);

  const chatContent = (
    <div
      className={cn("flex flex-1 flex-col min-h-0 overflow-hidden", isNewChat && "justify-center")}
    >
      {!isNewChat && (
        <div className="relative flex min-h-0 flex-1">
          <ConversationTimeline
            activeId={activeId}
            isHomeRoute={isHomeRoute}
            detailLoading={detailLoading}
            detailError={detailError}
            selectedNodeMessages={selectedNodeMessages}
            isGenerating={detail?.isGenerating ?? false}
            settings={settings}
            conversationAssistantId={detail?.assistantId ?? null}
            scrollInstance={conversationScroll}
            pendingMessages={pendingMessages}
            isAtBottom={conversationScroll.isAtBottom}
            onEdit={handleStartEdit}
            onDelete={handleDeleteMessage}
            onFork={handleForkMessage}
            onRegenerate={handleRegenerate}
            onSelectBranch={handleSelectBranch}
            onToolApproval={handleToolApproval}
          />
        </div>
      )}

      <div>
        {isNewChat && (
          <div className="mb-4 text-center">
            <div className="mb-3 flex justify-center">
              <Logo className="size-16 rounded-2xl" />
            </div>
            <p className="text-lg text-muted-foreground">{t("conversations.welcome_prompt")}</p>
          </div>
        )}
        <ChatInput
          value={inputText}
          attachments={inputAttachments}
          conversation={detail}
          ready={draftKey !== null}
          isGenerating={detail?.isGenerating ?? false}
          disabled={detailLoading || Boolean(detailError)}
          onValueChange={handleInputTextChange}
          onAddParts={handleAddInputParts}
          suggestions={displaySuggestions}
          onSuggestionClick={handleClickSuggestion}
          isEditing={Boolean(editingSession)}
          onCancelEdit={editingSession ? handleCancelEdit : undefined}
          shouldDeleteFileOnRemove={shouldDeleteAttachmentFileOnRemove}
          onRemovePart={handleRemoveInputPart}
          onSend={handleSend}
          onStop={activeId ? handleStop : undefined}
          onExportConversation={
            detail && detail.messages.length > 0
              ? (includeReasoning: boolean) => {
                  const content = convertConversationToMarkdown(detail, includeReasoning);
                  const filename = `${detail.title || "conversation"}.md`;
                  downloadMarkdown(content, filename);
                }
              : undefined
          }
        />
      </div>
    </div>
  );

  return (
    <SidebarProvider defaultOpen className="h-svh overflow-hidden">
      <ConversationSidebar
        conversations={conversations}
        activeId={activeId}
        loading={loading}
        error={error}
        hasMore={hasMore}
        loadMore={loadMore}
        userName={
          settings?.displaySetting.userNickname?.trim() || t("conversations.user.default_name")
        }
        userAvatar={settings?.displaySetting.userAvatar}
        assistants={assistants}
        assistantTags={settings?.assistantTags ?? []}
        currentAssistantId={currentAssistantId}
        onSelect={handleSelect}
        onAssistantChange={handleAssistantChange}
        onPin={handleTogglePinConversation}
        onRegenerateTitle={handleRegenerateConversationTitle}
        onMoveToAssistant={handleMoveConversation}
        onUpdateTitle={handleUpdateConversationTitle}
        onDelete={handleDeleteConversation}
        onCreateConversation={handleCreateConversation}
        webAuthEnabled={settings?.webServerJwtEnabled === true}
        folders={folders}
        selectedFolderId={selectedFolderId}
        onSelectFolder={handleSelectFolder}
        onCreateFolder={handleCreateFolder}
        onRenameFolder={handleRenameFolder}
        onDeleteFolder={handleDeleteFolder}
        onMoveToFolder={handleMoveConversationToFolder}
      />
      <SidebarInset className="flex min-h-svh flex-col overflow-hidden">
        <div className="flex items-center gap-2 border-b px-4 py-3">
          <SidebarTrigger />
          <div className="min-w-0 flex-1">
            <div className="truncate text-sm text-muted-foreground">
              {activeConversation
                ? activeConversation.title
                : t("conversations.header.select_conversation")}
            </div>
            {currentModel && currentProvider ? (
              <div className="truncate text-xs text-muted-foreground/80">
                {`${getAssistantDisplayName(currentAssistant?.name)} / ${getModelDisplayName(currentModel.displayName, currentModel.modelId)} (${currentProvider.name})`}
              </div>
            ) : null}
          </div>
        </div>

        {!isMobile ? (
          <ResizablePanelGroup orientation="horizontal" className="min-h-0 flex-1">
            <ResizablePanel
              defaultSize={hasWorkbenchPanel ? 64 : 100}
              minSize={40}
              className="flex min-h-0 flex-col"
            >
              {chatContent}
            </ResizablePanel>
            <ResizableHandle
              withHandle
              className={cn(!hasWorkbenchPanel && "pointer-events-none opacity-0")}
            />
            <ResizablePanel
              defaultSize={hasWorkbenchPanel ? 36 : 0}
              minSize={24}
              collapsible
              collapsedSize={0}
              panelRef={workbenchPanelRef}
              className="flex min-h-0 flex-col"
            >
              {panel ? (
                <WorkbenchHost panel={panel} onClose={closePanel} className="border-l-0" />
              ) : null}
            </ResizablePanel>
          </ResizablePanelGroup>
        ) : (
          chatContent
        )}

        {isMobile && panel ? (
          <Drawer
            open={hasWorkbenchPanel}
            onOpenChange={(open) => {
              if (!open) {
                closePanel();
              }
            }}
            direction="bottom"
          >
            <DrawerContent className="h-[85vh] max-h-[85vh]">
              <WorkbenchHost panel={panel} onClose={closePanel} className="border-l-0" />
            </DrawerContent>
          </Drawer>
        ) : null}
      </SidebarInset>
    </SidebarProvider>
  );
}
