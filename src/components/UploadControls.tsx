import { useState } from "react";
import { useRouter } from "expo-router";
import webDavUploadEngine, { type EngineSnapshot } from "../../modules/webdav-upload-engine";
import { ActionButton, IconAction, Panel } from "./ui";
import { UploadProgress } from "./UploadProgress";
import { useEngineSnapshot } from "@/lib/engine-query";

/** One set of upload controls shared by Backups and Status. */
export function UploadControls({ snapshot, now, onError, onScanned, showShortcuts }: {
  snapshot: EngineSnapshot;
  now: number;
  onError: (message: string | undefined) => void;
  showShortcuts?: boolean;
  onScanned?: () => Promise<unknown>;
}) {
  const router = useRouter();
  const { refetch } = useEngineSnapshot();
  const [scanning, setScanning] = useState(false);
  const [pausing, setPausing] = useState(false);
  const paused = snapshot.engine.state === "paused";
  const stopped = snapshot.worker.state === "stopped";
  const connected = snapshot.account.status === "connected" && snapshot.sources.length > 0;
  const scan = async () => {
    setScanning(true);
    onError(undefined);
    try {
      const result = await webDavUploadEngine.scanNow();
      if (!result.ok) onError(result.error.message);
      await Promise.all([refetch(), onScanned?.()]);
    } catch { onError("Could not scan backup folders. Please try again."); }
    finally { setScanning(false); }
  };
  const toggle = async () => {
    setPausing(true);
    onError(undefined);
    try {
      const result = paused || stopped ? await webDavUploadEngine.resume() : await webDavUploadEngine.pause();
      if (!result.ok) onError(result.error.message);
      await refetch();
    } catch { onError("Could not change backup state. Please try again."); }
    finally { setPausing(false); }
  };
  return (
    <Panel compact>
      <UploadProgress snapshot={snapshot} now={now}
        leadingAction={connected ? (
          <IconAction icon={paused || stopped ? "play" : "pause"} disabled={pausing} loading={pausing}
            style={{ margin: 0, width: 40, height: 32 }} hitSlop={8}
            label={paused ? "Resume uploads" : stopped ? "Start uploads" : "Pause uploads"}
            onPress={() => void toggle()} />
        ) : undefined}
        onRescan={connected ? () => void scan() : undefined} scanning={scanning} />
      {snapshot.worker.state === "waiting" && snapshot.worker.reason === "Destination change unfinished" ? (
        <ActionButton label="Continue destination change" onPress={() => router.navigate("/settings")} />
      ) : null}
      {snapshot.worker.state === "waiting" && snapshot.worker.reason === "Background uploads are restricted" ? (
        <ActionButton label="Open battery settings" onPress={async () => {
          const result = await webDavUploadEngine.openBackgroundSettings();
          if (!result.ok) onError("Battery settings could not be opened.");
        }} />
      ) : null}
      {showShortcuts && connected && snapshot.blockers.some((item) => item.kind === "permission") ? (
        <ActionButton label="Restore folder access" onPress={() => router.navigate("/status")} />
      ) : null}
      {showShortcuts && snapshot.blockers.some((item) => item.kind === "account") && snapshot.account.status !== "not_configured" ? (
        <ActionButton label="Open account settings" onPress={() => router.navigate({ pathname: "/settings", params: { account: "open" } })} />
      ) : null}
    </Panel>
  );
}
