import { useState } from "react";
import { useIsFocused, useRouter } from "expo-router";
import { FlatList, Pressable, Text, View } from "react-native";
import { Icon } from "react-native-paper";
import { SafeAreaView } from "react-native-safe-area-context";
import webDavUploadEngine from "../../modules/webdav-upload-engine";
import { ActionButton, ErrorNotice, IconAction, LoadingState } from "@/components/ui";
import { useEngineSnapshot, useUnresolvedFailures } from "@/lib/engine-query";

export default function FailedUploadsScreen() {
  const router = useRouter();
  const failures = useUnresolvedFailures(useIsFocused());
  const { data: snapshot } = useEngineSnapshot();
  const accountBlocked = snapshot?.blockers.some((item) => item.kind === "account");
  const [retrying, setRetrying] = useState(false);
  const [error, setError] = useState<string>();

  const retry = async () => {
    setRetrying(true);
    setError(undefined);
    try {
      const result = await webDavUploadEngine.retryFailed();
      if (!result.ok) setError(result.error.message);
      else await failures.refetch();
    } catch {
      setError("Could not queue the uploads.");
    } finally {
      setRetrying(false);
    }
  };

  return (
    <SafeAreaView className="flex-1 bg-canvas-light dark:bg-canvas-dark">
      <View className="flex-row items-center gap-2 p-2">
        <IconAction icon="arrow-left" label="Back" onPress={() => router.canGoBack() ? router.back() : router.replace("/status")} />
        <Text accessibilityRole="header" className="flex-1 text-base font-semibold text-ink-light dark:text-ink-dark">Failed uploads</Text>
        {accountBlocked ? (
          <ActionButton label="Open account settings" onPress={() => router.navigate({ pathname: "/settings", params: { account: "open" } })} />
        ) : failures.data?.length ? (
          <ActionButton icon="reload" label="Retry all" loading={retrying} disabled={retrying} onPress={() => void retry()} />
        ) : null}
      </View>
      {error ? <Text className="p-2 text-base text-red-700 dark:text-red-300">{error}</Text> : null}
      <FlatList
        contentContainerClassName="gap-2 p-2"
        data={failures.data}
        keyExtractor={(file) => file.jobId}
        ListEmptyComponent={failures.isLoading ? <LoadingState label="Loading files…" /> : failures.error ? (
          <ErrorNotice message="Could not load failed uploads." onRetry={() => void failures.refetch()} />
        ) : <Text accessibilityLiveRegion="polite" className="text-base text-ink-light dark:text-ink-dark">No failed uploads.</Text>}
        renderItem={({ item }) => (
          <Pressable accessibilityRole="button" className="flex-row items-center gap-2 rounded-lg bg-panel-light p-2 dark:bg-panel-dark"
            onPress={() => router.push({ pathname: "/upload-failure", params: { jobId: item.jobId, fromFailures: "1" } })}>
            <View className="flex-1 gap-1">
              <Text className="text-base font-semibold text-ink-light dark:text-ink-dark">{item.fileName}</Text>
              <Text className="text-base text-muted-light dark:text-muted-dark">{item.sourceName}</Text>
              <Text className="text-base text-red-700 dark:text-red-300">{item.message}</Text>
            </View>
            <Icon source="chevron-right" size={24} />
          </Pressable>
        )}
      />
    </SafeAreaView>
  );
}
