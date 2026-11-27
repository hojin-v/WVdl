import assert from "node:assert/strict";
import test from "node:test";
import { mediaUrl, mediaType, mergeCandidate } from "../extension/media.mjs";

test("classify media by extension or response content type", () => {
  assert.equal(mediaType(mediaUrl("https://cdn.example/live?token=abc"), "application/vnd.apple.mpegurl"), "HLS");
  assert.equal(mediaType(mediaUrl("https://cdn.example/a"), "application/dash+xml; charset=utf-8"), "DASH");
  assert.equal(mediaType(mediaUrl("/clip.webm?sig=1", "https://example.com/watch")), "WebM");
  assert.equal(mediaType(mediaUrl("https://cdn.example/a"), "video/mp4"), "MP4");
  assert.equal(mediaType(mediaUrl("https://cdn.example/a.m3u8"), "text/html"), null);
  assert.equal(mediaType(mediaUrl("https://cdn.example/audio-1.m4s"), "audio/mp4"), null);
  assert.equal(mediaType(mediaUrl("https://cdn.example/init.mp4"), "video/mp4", "xmlhttprequest"), null);
});

test("accept only ordinary HTTP(S) sources and keep signed queries", () => {
  assert.equal(mediaUrl("blob:https://example.com/id"), null);
  assert.equal(mediaUrl("https://user:pass@example.com/file"), null);
  assert.equal(mediaUrl("/file.mp4?id=x%2By#t=50", "https://example.com/").href, "https://example.com/file.mp4?id=x%2By");
});

test("replace a declared source with the observed response and keep sources bounded", () => {
  const url = "https://cdn.example/stream";
  const first = { url, type: "HLS", observed: false, referrer: "https://example.com/video" };
  const observed = mergeCandidate([first], { url, type: "HLS", observed: true, failure: 403 });
  assert.equal(observed[0].failure, 403);
  assert.equal(observed[0].referrer, first.referrer);
  assert.equal(mergeCandidate(observed, first)[0].observed, true);
  assert.equal(mergeCandidate(observed, { url, type: "HLS", observed: true, failure: 0 })[0].failure, 0);
  assert.equal(mergeCandidate(observed, { url: `${url}/next` }, 1).length, 1);
});
