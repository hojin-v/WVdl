import assert from "node:assert/strict";
import test from "node:test";
import {
  applyVideoMetaToCatalog,
  isLikelyAdItem,
  mediaType,
  mediaUrl,
  mergeCandidate,
  parseHlsKeySchedule,
  parseMasterVariants,
  parseMediaDuration,
  upsertPlaylistItem,
} from "../extension/media.mjs";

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

test("parse HLS master variants sorted highest-first and merge child variant duration", () => {
  const masterUrl = "https://cdn.example/vid/playlist.m3u8";
  const masterBody = [
    "#EXTM3U",
    "#EXT-X-STREAM-INF:BANDWIDTH=1500000,AVERAGE-BANDWIDTH=800000,RESOLUTION=640x360",
    "360p/video.m3u8",
    "#EXT-X-STREAM-INF:BANDWIDTH=4500000,AVERAGE-BANDWIDTH=2100000,RESOLUTION=1280x720",
    "720p/video.m3u8",
  ].join("\n");
  const childBody = "#EXTM3U\n#EXTINF:4.0,\nseg0.jpeg\n#EXTINF:6.5,\nseg1.jpeg\n";

  const variants = parseMasterVariants(masterUrl, masterBody, "https://site.example/watch");
  assert.equal(variants.length, 2);
  assert.equal(variants[0].height, 720);
  assert.equal(variants[0].url, "https://cdn.example/vid/720p/video.m3u8");
  assert.equal(variants[1].height, 360);
  assert.equal(parseMediaDuration(childBody), 10.5);

  let seq = 1;
  const nextId = () => `m${seq++}`;
  let state = upsertPlaylistItem([], { url: masterUrl, kind: "HLS", referrer: "https://site.example/watch", body: masterBody, nextId });
  state = upsertPlaylistItem(state.items, { url: "https://cdn.example/vid/360p/video.m3u8", kind: "HLS", referrer: "https://site.example/watch", body: childBody, nextId });
  assert.equal(state.items.length, 1);
  assert.equal(state.items[0].durationSec, 10.5);
  assert.equal(state.items[0].qualities[0].durationSec, 10.5);
});

test("enrich single-variant HLS with video metadata and identify ad MP4 chunks", () => {
  const items = [{
    id: "m1",
    url: "https://cdn.example/v/c.html",
    type: "HLS",
    referrer: "https://player.example/embed",
    durationSec: 120,
    videoWidth: 0,
    videoHeight: 0,
    qualities: [],
  }];
  applyVideoMetaToCatalog(items, { frameUrl: "https://player.example/embed", width: 1920, height: 1080, duration: 120, src: "blob:https://player.example/1" });
  assert.equal(items[0].videoHeight, 1080);
  assert.equal(isLikelyAdItem({ url: "https://ad.example/1949_AbCdEf_1795781862.mp4", type: "MP4" }), true);
  assert.equal(isLikelyAdItem(items[0]), false);
});

test("extract rotating HLS key schedule and ignore preview gif thumbnails", () => {
  assert.equal(mediaType(mediaUrl("https://cdn.example/preview.gif"), "video/mp4"), null);
  const body = [
    "#EXTM3U",
    '#EXT-X-KEY:METHOD=AES-128,URI="/v/session?p=0"',
    "#EXTINF:10.0,",
    "seg0.ts",
    "#EXTINF:10.0,",
    "seg1.ts",
    '#EXT-X-KEY:METHOD=AES-128,URI="/v/session?p=1"',
    "#EXTINF:10.0,",
    "seg2.ts",
  ].join("\n");
  const schedule = parseHlsKeySchedule("https://cdn.example/cast/v.html", body);
  assert.equal(schedule.length, 2);
  assert.equal(schedule[0].uri, "https://cdn.example/v/session?p=0");
  assert.equal(schedule[0].seekSec, 0.5);
  assert.equal(schedule[0].spanSec, 20);
  assert.equal(schedule[1].uri, "https://cdn.example/v/session?p=1");
  assert.equal(schedule[1].seekSec, 20.5);
  assert.equal(schedule[1].spanSec, 10);
});

test("absorb EXT-X-MEDIA audio playlists into master item memberUrls", () => {
  const masterUrl = "https://video.twimg.com/amplify_video/1/pl/master.m3u8?v=cfc";
  const masterBody = [
    "#EXTM3U",
    '#EXT-X-MEDIA:NAME="Audio",TYPE=AUDIO,GROUP-ID="audio-128000",AUTOSELECT=YES,URI="/amplify_video/1/pl/mp4a/128000/a.m3u8"',
    '#EXT-X-STREAM-INF:BANDWIDTH=1400000,RESOLUTION=1288x696,AUDIO="audio-128000"',
    "/amplify_video/1/pl/avc1/1288x696/v.m3u8",
  ].join("\n");
  const audioBody = "#EXTM3U\n#EXTINF:3.0,\nseg0.m4s\n#EXTINF:3.0,\nseg1.m4s\n";
  let seq = 1;
  const nextId = () => `m${seq++}`;
  let state = upsertPlaylistItem([], { url: masterUrl, kind: "HLS", referrer: "https://x.com/u/status/1", body: masterBody, nextId });
  state = upsertPlaylistItem(state.items, {
    url: "https://video.twimg.com/amplify_video/1/pl/mp4a/128000/a.m3u8",
    kind: "HLS",
    referrer: "https://x.com/u/status/1",
    body: audioBody,
    nextId,
  });
  assert.equal(state.items.length, 1);
  assert.equal(state.items[0].durationSec, 6);
});
