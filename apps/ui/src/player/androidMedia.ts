// The Android app's media notification and lock screen controls. The webview doesn't pass the
// Media Session on to Android, so the app adds its own bridge: the page tells it what plays
// (window.LooptoneAndroid, MediaBridge.kt), and its buttons call window.looptoneMedia. The page also
// says when it shows, since the app keeps its splash screen until then.

import type { Track } from "@looptone/core";

export type AndroidMediaAction = "play" | "pause" | "next" | "previous" | "playMediaId";

/** Find the selected song, preferring its clicked slot when a collection contains duplicates. */
export function androidQueueStart(
  tracks: readonly { id: string }[],
  position: string,
  selectedId: string,
): number {
  const index = Number(position);
  if (Number.isInteger(index) && index >= 0 && tracks[index]?.id === selectedId) return index;
  return tracks.findIndex(({ id }) => id === selectedId);
}

declare global {
  interface Window {
    /** Present inside the Android app. */
    LooptoneAndroid?: { shown: () => void; update: (json: string) => void };
    /** What the Android app's media buttons call. */
    looptoneMedia?: (action: AndroidMediaAction, mediaId?: string) => void;
  }
}

/** Tell the Android app that the first screen is there. Does nothing elsewhere. */
export function endAndroidSplash(): void {
  window.LooptoneAndroid?.shown();
}

/** Tell the Android app what plays, or null when nothing does. Does nothing elsewhere. */
export function showOnAndroid(track: Track | null, playing: boolean, positionMs = 0): void {
  if (!window.LooptoneAndroid) return;
  window.LooptoneAndroid.update(
    JSON.stringify({
      hasTrack: track !== null,
      id: track?.id ?? "",
      title: track?.title ?? "",
      artist: track?.artists.map((a) => a.name).join(", ") ?? "",
      album: track?.album?.name ?? "",
      artworkUrl: track?.artworkUrl ?? "",
      durationMs: track?.durationMs ?? 0,
      positionMs,
      playing,
    }),
  );
}

/** Let the Android app's buttons reach `handle`. Returns the function that stops it. */
export function listenToAndroid(
  handle: (action: AndroidMediaAction, mediaId?: string) => void,
): () => void {
  if (!window.LooptoneAndroid) return () => {};
  window.looptoneMedia = handle;
  return () => {
    if (window.looptoneMedia === handle) delete window.looptoneMedia;
  };
}
