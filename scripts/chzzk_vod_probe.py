#!/usr/bin/env python3
"""Public CHZZK VOD integration probe. Does not download entire long broadcasts.

Checks: public VOD metadata -> actual DASH MP4 candidate -> origin HEAD ->
first 1 MiB (or a complete file if <=16 MiB) -> MP4 signature.
No authentication, DRM bypass, or private content.
"""
import os
import sys
import urllib.request
import urllib.parse
import urllib.error
import xml.etree.ElementTree as ET

VIDEO_NO = os.environ.get("CHZZK_VIDEO_NO", "15779422")
HEADERS = {"User-Agent": "Mozilla/5.0 StreamShelf integration probe", "Accept": "*/*"}
MAX_PROBE = 1024 * 1024
MAX_COMPLETE = 16 * 1024 * 1024

def fetch(url, accept="*/*", method="GET", headers=None):
    req = urllib.request.Request(
        url, method=method,
        headers={**HEADERS, "Accept": accept, **(headers or {})},
    )
    try:
        return urllib.request.urlopen(req, timeout=20)
    except urllib.error.HTTPError as exc:
        print(f"HTTP {exc.code}: {urllib.parse.urlsplit(url).hostname}", flush=True)
        raise

def safe_host(url):
    u = urllib.parse.urlsplit(url)
    h = (u.hostname or "").lower()
    return (u.scheme == "https" and u.port in (None, 443) and
            any(h == suffix or h.endswith("." + suffix)
                for suffix in ("naver.com", "naver.net", "navercloud.com", "pstatic.net")) or
            (h.endswith("-naver-vod.akamaized.net") and h.count(".") == 2))

def find_candidates(xml_text, manifest_url):
    root = ET.fromstring(xml_text)
    found = []
    for adaptation in root.iter():
        if adaptation.tag.split("}")[-1] != "AdaptationSet":
            continue
        protected = any(n.tag.split("}")[-1] == "ContentProtection" for n in adaptation)
        for rep in adaptation:
            if rep.tag.split("}")[-1] != "Representation":
                continue
            if protected or any(n.tag.split("}")[-1] == "ContentProtection" for n in rep):
                continue
            if rep.get("mimeType", adaptation.get("mimeType")) != "video/mp4":
                continue
            w, h = rep.get("width", adaptation.get("width")), rep.get("height", adaptation.get("height"))
            if not w or not h:
                continue
            base = next((e.text.strip() for e in rep
                         if e.tag.split("}")[-1] == "BaseURL" and e.text), None)
            if not base:
                base = next((e.text.strip() for e in adaptation
                             if e.tag.split("}")[-1] == "BaseURL" and e.text), None)
            if not base:
                continue
            url = urllib.parse.urljoin(manifest_url, base)
            if safe_host(url):
                found.append((min(int(w), int(h)), url))
    return sorted(found, reverse=True)

def run():
    if not VIDEO_NO.isdecimal() or len(VIDEO_NO) > 20:
        raise ValueError("CHZZK_VIDEO_NO must be a numeric VOD ID")
    print(f"CHZZK probe: video/{VIDEO_NO}", flush=True)
    with fetch(f"https://api.chzzk.naver.com/service/v2/videos/{VIDEO_NO}",
               "application/json") as response:
        import json
        metadata = json.load(response)
    content = metadata.get("content") or {}
    print(f"Metadata API: code={metadata.get('code')}, "
          f"videoTitle={'present' if content.get('videoTitle') else 'absent'}, "
          f"duration={content.get('duration')}", flush=True)
    if metadata.get("code") != 200:
        raise RuntimeError(f"VOD metadata failure: {metadata.get('code')}")
    if content.get("adult") or content.get("membershipBenefitType") == "MEMBER_ONLY":
        raise RuntimeError("Restricted VOD; test stops without downloading")
    video_id, key = content.get("videoId"), content.get("inKey")
    if content.get("encryptionType"):
        raise RuntimeError("Encrypted VOD; test stops without downloading")
    if not video_id or not key:
        raise RuntimeError("Missing public DASH videoId/inKey (possibly not encoded yet)")
    manifest_url = ("https://apis.naver.com/neonplayer/vodplay/v2/playback/" +
                    urllib.parse.quote(str(video_id), safe="") +
                    "?key=" + urllib.parse.quote(str(key), safe=""))
    with fetch(manifest_url, "application/dash+xml") as response:
        manifest = response.read(3 * 1024 * 1024 + 1)
    if len(manifest) > 3 * 1024 * 1024:
        raise RuntimeError("DASH manifest too large")
    options = find_candidates(manifest, manifest_url)
    print("DASH MP4 variants: " + (", ".join(str(h) + "p" for h, _ in options)
                                if options else "none"), flush=True)
    if not options:
        doc = ET.fromstring(manifest)
        print("Manifest root:", doc.tag.split("}")[-1], "bytes:", len(manifest), flush=True)
        for adaptation in (a for a in doc.iter() if a.tag.split("}")[-1] == "AdaptationSet"):
            reps = [r for r in adaptation if r.tag.split("}")[-1] == "Representation"]
            print("Adaptation mime:", adaptation.get("mimeType"), "reps:", len(reps),
                  "protection:", any(x.tag.split("}")[-1] == "ContentProtection" for x in adaptation),
                  flush=True)
            for rep in reps[:8]:
                bases = [c.text or "" for c in rep if c.tag.split("}")[-1] == "BaseURL"]
                print("Rep:", {k: v for k, v in rep.attrib.items()
                                if k in ("mimeType", "width", "height", "bandwidth", "id", "qualityId")},
                      "base_count:", len(bases),
                      "base_hosts:", [urllib.parse.urlsplit(b).hostname for b in bases],
                      "base_schemes:", [urllib.parse.urlsplit(b).scheme for b in bases],
                      "base_path_extension:", [urllib.parse.urlsplit(b).path.rsplit(".", 1)[-1][-10:] for b in bases],
                      "protected:", any(c.tag.split("}")[-1] == "ContentProtection" for c in rep),
                      flush=True)
        raise RuntimeError("No supported public progressive MP4 BaseURL in manifest")
    height, address = options[0]
    print(f"Chosen: {height}p @ {urllib.parse.urlsplit(address).hostname}", flush=True)
    try:
        with fetch(address, method="HEAD") as response:
            length = int(response.headers.get("Content-Length", "0"))
            print(f"HEAD: HTTP {response.status}, content-length={length or 'unknown'}", flush=True)
    except (urllib.error.HTTPError, OSError) as e:
        length = 0
        print("HEAD unsupported; will try ranged GET", flush=True)

    amount = length if 0 < length <= MAX_COMPLETE else MAX_PROBE
    if 0 < length <= MAX_COMPLETE:
        print("Small file: attempting full transfer", flush=True)
    else:
        print("Large/unknown file: validating bounded byte-range transfer, NOT full VOD", flush=True)

    with fetch(address, headers={"Range": f"bytes=0-{amount - 1}"}) as response:
        code = response.status
        data = response.read(amount + 1)
        content_range = response.headers.get("Content-Range", "")
        print(f"GET: HTTP {code}, bytes_read={len(data)}, range={'yes' if content_range else 'no'}",
              flush=True)
    if len(data) < 12 or data[4:8] not in (b"ftyp", b"styp"):
        raise RuntimeError("Download did not start with a valid MP4 header (ftyp/styp)")
    if 0 < length <= MAX_COMPLETE and len(data) != length:
        raise RuntimeError(f"Full transfer incomplete: got={len(data)} expected={length}")
    if len(data) > amount:
        if length > 0 and length <= MAX_COMPLETE:
            raise RuntimeError("Unexpected transfer beyond specified full size")
        data = data[:amount]
    print(f"PASS: public MP4 HTTP download validated ({len(data)} bytes). "
          f"Full file: {'yes' if length and length <= MAX_COMPLETE else 'no'}",
          flush=True)

if __name__ == "__main__":
    try:
        run()
    except Exception as e:
        print(f"FAIL: {type(e).__name__}: {e}", file=sys.stderr, flush=True)
        sys.exit(1)
