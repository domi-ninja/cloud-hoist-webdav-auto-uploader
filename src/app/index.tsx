import { useState } from "react";
import { usePathname } from "expo-router";
import { SafeAreaView } from "react-native-safe-area-context";
import { FlatList, RefreshControl, Text, View } from "react-native";
import { Snackbar } from "react-native-paper";

import webDavUploadEngine from "../../modules/webdav-upload-engine";
import { AccountConnection } from "@/features/account/AccountConnection";
import { MediaFolderSuggestion } from "@/features/sources/MediaFolderSuggestion";
import { HiddenMediaFolders } from "@/features/sources/HiddenMediaFolders";
import { mediaFolderId, mediaFolderSuggestions } from "@/features/sources/media-folder-suggestions";
import { useAppPreferences } from "@/lib/app-preferences";
import type { MediaFolder, SourceSelection } from "../../modules/webdav-upload-engine";
import { SourceEditor } from "@/features/sources/SourceEditor";
import {
    type SourcePickerMode,
} from "@/features/sources/source-editor-state";
import { useEngineSnapshot, useMediaFolders } from "@/lib/engine-query";
import { useNow } from "@/lib/use-now";
import {
  ActionButton,
  ErrorNotice,
  LoadingState,
} from "@/components/ui";
import { UploadControls } from "@/components/UploadControls";
import { ScreenHeader } from "@/components/ScreenHeader";

export default function HomeScreen() {
  const focused = usePathname() === "/";
  const { hiddenMediaFolders, setHiddenMediaFolders } = useAppPreferences();
  const [lastHiddenFolder, setLastHiddenFolder] = useState<MediaFolder>();
  const [initialSelection, setInitialSelection] = useState<SourceSelection>();
  const [selectingFolder, setSelectingFolder] = useState(false);
  const { data: snapshot, error: snapshotError, refetch } = useEngineSnapshot();
  const [errorMessage, setErrorMessage] = useState<string>();
  const [editingSourceId, setEditingSourceId] = useState<string | "new">();
  const [pickerMode, setPickerMode] = useState<SourcePickerMode>("all");
  const [scanning, setScanning] = useState(false);
  const now = useNow();

  const scanNow = async () => {
    setScanning(true);
    setErrorMessage(undefined);

    try {
      const result = await webDavUploadEngine.scanNow();
      if (!result.ok) {
        setErrorMessage(result.error.message);
      }
      await refetch();
    } catch {
      setErrorMessage("Could not scan backup folders. Please try again.");
    } finally {
      setScanning(false);
    }
  };

  const refresh = async () => {
    if (snapshot?.account.status === "connected") {
      await Promise.all([scanNow(), media.refetch()]);
      return;
    }

    setScanning(true);
    try {
      await refetch();
    } finally {
      setScanning(false);
    }
  };

  const connected = snapshot?.account.status === "connected";
  const visibleSources = connected ? snapshot.sources : [];
  const media = useMediaFolders(connected && focused);
  const suggestions = mediaFolderSuggestions(media.data?.folders ?? [], visibleSources, hiddenMediaFolders);
  const editingSource =
    editingSourceId && editingSourceId !== "new"
      ? snapshot?.sources.find((source) => source.id === editingSourceId)
      : undefined;
  const startSuggestion = (folder: MediaFolder) => {
    setInitialSelection({ type: "media_folder", volumeName: folder.volumeName, relativePath: folder.relativePath });
    setPickerMode("media");
    setEditingSourceId("new");
  };
  const chooseFolder = async () => {
    setSelectingFolder(true);
    setErrorMessage(undefined);
    try {
      const result = await webDavUploadEngine.pickDocumentTree();
      if (!result.ok) { setErrorMessage(result.error.message); return; }
      if (!result.value) return;
      setInitialSelection({ type: "document_tree", treeUri: result.value.treeUri });
      setPickerMode("folder");
      setEditingSourceId("new");
    } catch { setErrorMessage("Could not open the folder picker. Try again."); }
    finally { setSelectingFolder(false); }
  };
  const hideSuggestion = async (folder: MediaFolder) => {
    try {
      await setHiddenMediaFolders([...hiddenMediaFolders, mediaFolderId(folder)]);
      setLastHiddenFolder(folder);
    } catch { setErrorMessage("Could not hide this suggestion."); }
  };
  const undoHide = async () => {
    if (!lastHiddenFolder) return;
    try {
      await setHiddenMediaFolders(hiddenMediaFolders.filter((id) => id !== mediaFolderId(lastHiddenFolder)));
      setLastHiddenFolder(undefined);
    } catch { setErrorMessage("Could not restore this suggestion."); }
  };
  const requestMediaAccess = async () => {
    const result = await webDavUploadEngine.requestMediaPermission();
    if (!result.ok) setErrorMessage(result.error.message);
    await media.refetch();
  };

  return (
    <SafeAreaView
      edges={["top", "left", "right"]}
      className="flex-1 bg-canvas-light dark:bg-canvas-dark"
    >
      <FlatList
        className="flex-1"
        contentContainerClassName="flex-grow p-2"
        data={suggestions}
        ItemSeparatorComponent={() => <View className="h-2" />}
        keyboardShouldPersistTaps="handled"
        keyExtractor={mediaFolderId}
        ListHeaderComponent={
          <View className="mb-2 gap-2">
            <ScreenHeader title="Backups" account={snapshot?.account} />
            {snapshot ? (
              <UploadControls showShortcuts snapshot={snapshot} now={now} onError={setErrorMessage} onScanned={() => media.refetch()} />
            ) : <LoadingState label="Loading backups…" />}
            {errorMessage || snapshotError ? (
              <ErrorNotice
                message={errorMessage ?? "Backups could not be loaded."}
                onRetry={() => void refetch()}
              />
            ) : null}
            {snapshot && snapshot.account.status !== "connected" ? (
              <AccountConnection account={snapshot.account} />
            ) : null}
            {connected ? (
              <View className="mt-2 gap-2">
                <Text accessibilityRole="header" className="text-base font-semibold text-ink-light dark:text-ink-dark">Start backing up folder</Text>
                {media.data?.permission.access === "denied" || media.data?.permission.access === "partial" ? (
                  <ActionButton icon="image-search-outline" label={media.data.permission.access === "denied" ? "Find media folders" : "Allow all media folders"}
                    onPress={() => void requestMediaAccess()} />
                ) : null}
                {media.isLoading ? <LoadingState label="Finding media folders…" /> : null}
                {media.error ? <ErrorNotice message="Media folders could not be loaded." onRetry={() => void media.refetch()} /> : null}
                {!media.isLoading && media.data?.permission.access !== "denied" && !suggestions.length ? (
                  <Text className="text-base text-muted-light dark:text-muted-dark">No more media folders to suggest.</Text>
                ) : null}
              </View>
            ) : null}
          </View>
        }
        ListFooterComponent={connected ? (
          <View className="mt-2 gap-2">
            <ActionButton icon="folder-outline" label="Choose other directory to back up" disabled={selectingFolder}
              loading={selectingFolder} onPress={() => void chooseFolder()} />
            <HiddenMediaFolders folders={hiddenMediaFolders} sources={visibleSources} mediaFolders={media.data?.folders ?? []}
              previewStatus={media.error ? "Media folders could not be loaded." : media.isLoading ? "Finding media folders…" :
                media.data?.permission.access === "denied" ? "Allow media access to preview folders." :
                media.data?.permission.access === "partial" ? "Preview includes only media you have allowed." : undefined}
              onSave={(previous, uri) => setHiddenMediaFolders([...new Set([
                ...hiddenMediaFolders.filter((id) => id !== previous), uri,
              ])])}
              onRestore={(id) => {
                void setHiddenMediaFolders(hiddenMediaFolders.filter((hidden) => hidden !== id))
                  .catch(() => setErrorMessage("Could not restore this suggestion."));
              }}
              onRestoreAll={() => {
                void setHiddenMediaFolders([]).catch(() => setErrorMessage("Could not restore hidden suggestions."));
              }} />
          </View>
        ) : null}
        refreshControl={
          <RefreshControl
            refreshing={scanning}
            onRefresh={() => void refresh()}
          />
        }
        renderItem={({ item: folder }) => (
          <MediaFolderSuggestion folder={folder} onStart={() => startSuggestion(folder)} onHide={() => void hideSuggestion(folder)} />
        )}
      />
      <Snackbar visible={Boolean(lastHiddenFolder)} onDismiss={() => setLastHiddenFolder(undefined)}
        action={{ label: "Undo", onPress: () => void undoHide() }} duration={7_000}>
        Folder hidden
      </Snackbar>
      {connected && editingSourceId ? (
        <SourceEditor
          key={editingSourceId}
          onClose={() => setEditingSourceId(undefined)}
          onEditExisting={setEditingSourceId}
          onSaved={() => {
            setEditingSourceId(undefined);
            void refetch();
          }}
          initialSelection={initialSelection}
          pickerMode={editingSourceId === "new" ? pickerMode : "all"}
          source={editingSource}
          sources={snapshot.sources}
          visible
        />
      ) : null}
    </SafeAreaView>
  );
}
