import type { ReactNode } from "react";
import { Text, View } from "react-native";
import { useTheme } from "react-native-paper";

import type { EngineSnapshot } from "../../modules/webdav-upload-engine";
import { useRouter } from "expo-router";
import { ActionButton, IconAction } from "./ui";
import { ActiveUpload } from "./ActiveUpload";
import { activeUpload, engineStatus, uploadProgress, uploadRemainingTime } from "@/lib/upload-status";

export function UploadProgress({
  snapshot,
  now,
  leadingAction,
  onRescan,
  scanning = false,
}: {
  snapshot: EngineSnapshot;
  now: number;
  leadingAction?: ReactNode;
  onRescan?: () => void;
  scanning?: boolean;
}) {
  const { uploaded, total, fraction } = uploadProgress(snapshot);
  const theme = useTheme();
  const router = useRouter();
  const status = engineStatus(snapshot, now);
  const failed = snapshot.queue.failed;
  const failures = failed > 0 ? (
    <ActionButton label={`View ${failed} failed ${failed === 1 ? "upload" : "uploads"}`}
      compact tone="danger" onPress={() => router.navigate("/failed-uploads")} />
  ) : null;
  const label = `${uploaded}/${total} ${total === 1 ? "file" : "files"} uploaded`;
  const uploading = activeUpload(snapshot);
  const remainingTime = uploadRemainingTime(snapshot);
  const rescan = onRescan ? (
    <IconAction
      style={{ margin: 0, width: 40, height: 32 }}
      hitSlop={8}
      icon="refresh"
      label={scanning ? "Scanning…" : "Scan now"}
      loading={scanning}
      disabled={scanning}
      onPress={onRescan}
    />
  ) : null;

  if (snapshot.queue.queued + snapshot.queue.uploading === 0) {
    return (
      <>
        <View className="flex-row items-center gap-2">
          {leadingAction}
          <View className="flex-1">
            {status ? <Text accessibilityLiveRegion="polite" className="text-base text-ink-light dark:text-ink-dark">{status}</Text> : failures}
          </View>
          {rescan}
        </View>
        {status ? failures : null}
      </>
    );
  }

  return (
    <View className="gap-1">
      <View className="flex-row items-center gap-2">
        {leadingAction}
        <View
          accessible
          accessibilityRole="progressbar"
          accessibilityLabel="Upload progress"
          accessibilityValue={{ min: 0, max: total, now: uploaded, text: label }}
          accessibilityState={{ busy: snapshot.worker.state === "uploading" }}
          className="h-2 flex-1 overflow-hidden rounded"
          style={{ backgroundColor: theme.colors.outlineVariant }}
        >
          <View
            className="h-full"
            style={{ width: `${fraction * 100}%`, backgroundColor: theme.colors.primary }}
          />
        </View>
      </View>
      <View className="flex-row items-center gap-2">
        <Text className="flex-1 text-base font-semibold text-ink-light dark:text-ink-dark">{label}</Text>
        {remainingTime ? <Text className="text-base text-muted-light dark:text-muted-dark">{remainingTime}</Text> : null}
        {rescan}
      </View>
      {uploading ? <ActiveUpload fileName={uploading.fileName} /> : <Text
        accessibilityLiveRegion="polite"
        className="text-base text-muted-light dark:text-muted-dark"
      >
        {status}
      </Text>}
      {failures}
    </View>
  );
}
