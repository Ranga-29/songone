"""Standalone ShazamIO adapter run by a separately installed Python environment."""

import asyncio
import json
import sys
from urllib.parse import urlsplit


async def lookup(clip, *, skip_video=False):
    from shazamio import Serialize, Shazam

    async with Shazam() as shazam:
        response = await shazam.recognize(clip)
        if not response.get("track"):
            return None
        track = response["track"]
        matches = response.get("matches")
        match_count = len(matches) if isinstance(matches, list) else 0
        time_skew = 0.0
        freq_skew = 0.0
        if match_count > 0 and isinstance(matches[0], dict):
            try:
                time_skew = float(matches[0].get("timeskew", 0.0) or 0.0)
                freq_skew = float(matches[0].get("frequencyskew", 0.0) or 0.0)
            except (TypeError, ValueError):
                pass
        video_url = None
        for section in track.get("sections") or ():
            if not isinstance(section, dict) or section.get("type") != "VIDEO":
                continue
            actions = (section.get("youtubeurl") or {}).get("actions") or ()
            for action in actions:
                uri = action.get("uri") if isinstance(action, dict) else None
                if uri:
                    video_url = uri
                    break
            if video_url:
                break
        if video_url is None and not skip_video:
            try:
                link = Serialize.full_track(response).track.youtube_link
                if link and urlsplit(link).netloc in {"cdn.shazam.com", "www.shazam.com"}:
                    video = await asyncio.wait_for(shazam.get_youtube_data(link), timeout=5)
                    video_url = Serialize.youtube(video).uri
            except Exception:
                # A missing video result still leaves the artist and title available for search.
                pass
        return {
            "title": track["title"],
            "artist": track.get("subtitle", ""),
            "key": str(track.get("key") or ""),
            "url": video_url,
            "match_count": match_count,
            "time_skew": time_skew,
            "freq_skew": freq_skew,
        }


if __name__ == "__main__":
    try:
        skip_video = "--no-video" in sys.argv[1:]
        result = asyncio.run(
            asyncio.wait_for(lookup(sys.stdin.buffer.read(), skip_video=skip_video), timeout=16)
        )
        print(json.dumps(result))
    except ImportError:
        print(json.dumps({"error": "Install ShazamIO in the Python selected in Sources."}))
    except Exception as error:
        print(json.dumps({"error": f"Online recognition failed ({type(error).__name__})."}))
