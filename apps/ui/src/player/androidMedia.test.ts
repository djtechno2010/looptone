import { describe, expect, it } from "vitest";
import { androidQueueStart } from "./androidMedia";

describe("Android Auto queue selection", () => {
  it("plays the selected duplicate at its clicked position", () => {
    const tracks = [{ id: "mock-track" }, { id: "mock-track" }];

    expect(androidQueueStart(tracks, "1", "mock-track")).toBe(1);
  });

  it("falls back to the matching song if the collection changed after browsing", () => {
    const tracks = [{ id: "mock-other" }, { id: "mock-track" }];

    expect(androidQueueStart(tracks, "7", "mock-track")).toBe(1);
  });

  it("returns no selection when the track disappeared", () => {
    expect(androidQueueStart([], "0", "mock-track")).toBe(-1);
  });
});
