import { Fragment, useState } from "react";
import { useLocalSearchParams, usePathname, useRouter } from "expo-router";
import { Linking, ScrollView, Text, View } from "react-native";
import { useQuery } from "@tanstack/react-query";
import { Switch } from "react-native-paper";
import { SafeAreaView } from "react-native-safe-area-context";

import { project } from "@/config/project";
import { useEngineSnapshot } from "@/lib/engine-query";
import webDavUploadEngine, {
  type DestinationChangeRequest,
  type TransferConstraints,
} from "../../modules/webdav-upload-engine";
import { ActionButton, IconAction, Panel, Separator } from "@/components/ui";
import { AccountSettingsModal } from "@/features/account/AccountSettingsModal";
import { InstanceIcon } from "@/features/account/InstanceIcon";
import { DestinationChangeModal } from "@/features/sources/DestinationChangeModal";
import { RemoteFolderPicker } from "@/features/sources/RemoteFolderPicker";
import { formatRemoteRoot, useAppPreferences } from "@/lib/app-preferences";
import { ScreenHeader } from "@/components/ScreenHeader";
import { OpenSourceLicenses } from "@/features/about/OpenSourceLicenses";
import { BackgroundAccess } from "@/features/about/BackgroundAccess";
import { AppUpdates } from "@/features/about/AppUpdates";

type ConstraintKey = keyof TransferConstraints;

export default function SettingsScreen() {
  const router = useRouter();
  const params = useLocalSearchParams<{ account?: string }>();
  const { data: snapshot, error } = useEngineSnapshot();
  const { remoteRootPath } = useAppPreferences();
  const [saving, setSaving] = useState<ConstraintKey>();
  const [errorMessage, setErrorMessage] = useState<string>();
  const [accountOpen, setAccountOpen] = useState(false);
  const [choosingRoot, setChoosingRoot] = useState(false);
  const [rootError, setRootError] = useState<string>();
  const [destinationRequest, setDestinationRequest] = useState<DestinationChangeRequest>();
  const [resumingChange, setResumingChange] = useState(false);
  const focused = usePathname() === "/settings";
  const pending = useQuery({ queryKey: ["engine", "destination-change"], queryFn: async () => {
    const result = await webDavUploadEngine.getDestinationChange();
    if (!result.ok) throw new Error(result.error.message);
    return result.value;
  }, enabled: focused });

  const closeAccount = () => {
    setAccountOpen(false);
    if (params.account === "open") router.setParams({ account: undefined });
  };

  const toggle = async (key: ConstraintKey) => {
    if (!snapshot) return;
    setSaving(key);
    setErrorMessage(undefined);
    try {
      const result = await webDavUploadEngine.setTransferConstraints({
        ...snapshot.scheduler.constraints,
        [key]: !snapshot.scheduler.constraints[key],
      });
      if (!result.ok) setErrorMessage(result.error.message);
    } catch {
      setErrorMessage("Transfer rules could not be saved. Please try again.");
    } finally {
      setSaving(undefined);
    }
  };

  const options: { key: ConstraintKey; label: string }[] = [
    { key: "unmeteredOnly", label: "Wi-Fi or unmetered network only" },
    { key: "batteryNotLow", label: "Wait when battery is low" },
    { key: "requiresCharging", label: "Upload only while charging" },
  ];


  return (
    <SafeAreaView
      edges={["top", "left", "right"]}
      className="flex-1 bg-canvas-light dark:bg-canvas-dark"
    >
      <ScrollView
        keyboardShouldPersistTaps="handled"
        className="flex-1"
        contentContainerClassName="gap-2 p-2"
      >
        <ScreenHeader title="Settings" account={snapshot?.account} />
        {error || errorMessage ? (
          <Text
            accessibilityLiveRegion="polite"
            className="text-base text-red-700 dark:text-red-300"
          >
            {errorMessage ?? "Settings could not be loaded."}
          </Text>
        ) : null}
        {snapshot?.account.status === "connected" ? (
          <Panel>
            <View className="flex-row items-center gap-2">
              <InstanceIcon compact serverUrl={snapshot.account.serverUrl} />
              <View className="flex-1 gap-2">
                <Text className="text-base font-semibold text-ink-light dark:text-ink-dark">
                  {snapshot.account.displayName}
                </Text>
                <Text className="text-base text-muted-light dark:text-muted-dark">
                  {new URL(snapshot.account.serverUrl).host}
                </Text>
              </View>
              <IconAction
                icon="account-cog-outline"
                label="Account settings"
                onPress={() => setAccountOpen(true)}
              />
            </View>
          </Panel>
        ) : null}
        <Panel>
          <View className="flex-row items-center gap-2">
            <View className="flex-1 gap-2">
              <Text className="text-base font-semibold text-ink-light dark:text-ink-dark">
                Nextcloud upload root
              </Text>
              <Text className="text-base text-muted-light dark:text-muted-dark">
                {formatRemoteRoot(remoteRootPath)}
              </Text>
            </View>
            <IconAction
              icon={choosingRoot ? "chevron-up" : "folder-edit-outline"}
              disabled={Boolean(pending.data) || snapshot?.account.status !== "connected"}
              accessibilityState={{ expanded: choosingRoot }}
              label={
                choosingRoot ? "Hide folder browser" : "Choose upload root"
              }
              onPress={() => setChoosingRoot((open) => !open)}
              tone="primary"
            />
          </View>
          <Text className="text-base text-muted-light dark:text-muted-dark">
            Backup destinations stay inside this folder.
          </Text>
          {rootError ? (
            <Text
              accessibilityLiveRegion="polite"
              className="text-base text-red-700 dark:text-red-300"
            >
              {rootError}
            </Text>
          ) : null}
        </Panel>
        {choosingRoot ? (
          <RemoteFolderPicker
            onClose={() => setChoosingRoot(false)}
            initialPathSegments={remoteRootPath}
            onError={setRootError}
            onSelect={(pathSegments) => {
              setChoosingRoot(false);
              setDestinationRequest({ pathSegments, rootChange: true });
            }}
            title="Choose upload root"
          />
        ) : null}
        {pending.data ? <Panel compact>
          <Text className="text-base text-ink-light dark:text-ink-dark">Destination change unfinished</Text>
          <ActionButton label="Continue destination change" onPress={() => setResumingChange(true)} />
        </Panel> : null}
        <Text className="mt-2 text-base font-semibold text-ink-light dark:text-ink-dark">
          Transfer rules
        </Text>
        {!snapshot && !error ? (
          <Text className="text-base text-muted-light dark:text-muted-dark">
            Loading settings…
          </Text>
        ) : null}
        {snapshot ? (
          <Panel>
            {options.map((option, index) => {
              const checked = snapshot.scheduler.constraints[option.key];
              return (
                <Fragment key={option.key}>
                  {index ? <Separator /> : null}
                  <View className="min-h-12 flex-row items-center justify-between gap-2">
                    <Text className="shrink text-base text-ink-light dark:text-ink-dark">
                      {option.label}
                    </Text>
                    <Switch
                      hitSlop={8}
                      accessibilityLabel={option.label}
                      disabled={saving !== undefined}
                      onValueChange={() => void toggle(option.key)}
                      value={checked}
                    />
                  </View>
                </Fragment>
              );
            })}
            {saving ? (
              <Text
                accessibilityLiveRegion="polite"
                className="text-base text-muted-light dark:text-muted-dark"
              >
                Saving transfer rules…
              </Text>
            ) : null}
          </Panel>
        ) : null}
        <BackgroundAccess />
        <AppUpdates />
        <Panel>
          <Text className="text-base font-semibold text-ink-light dark:text-ink-dark">
            About
          </Text>
          <Text className="text-base text-muted-light dark:text-muted-dark">
            {project.displayName} · {project.license}
          </Text>
          <Text className="text-base text-muted-light dark:text-muted-dark">
            {project.description}
          </Text>
          <ActionButton icon="open-in-new" label="Read about Cloud Hoist" onPress={() => {
            void Linking.openURL(project.blogUrl).catch(() => setErrorMessage("The blog post could not be opened."));
          }} />
          <OpenSourceLicenses />
        </Panel>
      </ScrollView>
      {destinationRequest || (resumingChange && pending.data) ? <DestinationChangeModal
        request={destinationRequest} pending={resumingChange ? pending.data ?? undefined : undefined}
        onClose={() => { setDestinationRequest(undefined); setResumingChange(false); void pending.refetch(); }}
        onCompleted={() => { setDestinationRequest(undefined); setResumingChange(false); void pending.refetch(); }} /> : null}
      {(accountOpen || params.account === "open") &&
      snapshot?.account.status === "connected" ? (
        <AccountSettingsModal
          account={snapshot.account}
          key={snapshot.account.id}
          onClose={closeAccount}
          visible
        />
      ) : null}
    </SafeAreaView>
  );
}
