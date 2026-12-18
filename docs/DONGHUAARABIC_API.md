# DonghuaArabic API notes

This document records the public read-only requests observed in the website's browser network log. It deliberately excludes the public API key value and all temporary playback URLs.

## Supabase project

- Base URL: `https://bufmsnhskftbrjvagftv.supabase.co`
- REST API: `/rest/v1/`
- The website sends the public `apikey` header and the `public` profile headers.

## Catalogue table: anime

Observed fields include:

`id, title, title_en, description, cover_image, banner_image, genres, episodes_count, rating, rating_source, status, year, slug, is_featured, is_popular, is_published, created_at, updated_at, views_today, weekly_views, comments_count`

Observed homepage filters:
- Featured: `is_featured=eq.true` and `is_published=eq.true`
- Popular: `is_popular=eq.true` and `is_published=eq.true`, ordered by rating
- Latest: `is_published=eq.true`, ordered by created_at

## Episodes table: episodes

Observed fields include:

`id, anime_id, episode_number, episode_end, quality, title, content_type, is_published, scheduled_publish_at, views_today, last_view_date, video_sources, download_sources`

The website loads a series' episodes using `anime_id`, excludes trailer entries, and sorts by `episode_number` ascending. For playback it fetches an individual episode including `video_sources`.

## Playback notes

The inspected episode examples showed these provider families:

- OK.ru: MPEG-DASH manifest; quality variants from 144p through 1080p were observed.
- Odysee: HLS master playlist; 144p, 360p, 720p and 1080p variants were observed.
- BitChute / Server0: direct MP4 with HTTP Range support.
- Rumble: HLS playlist.
- Dailymotion: one observed embed returned Forbidden in the browser player; it remains unverified.

Temporary signed URLs, expiry values, cookies and clearance tokens must be requested afresh and must never be hard-coded.

## Implementation caveats

The current provider reads the public catalogue and episode metadata and recursively extracts URL values from the episode's `video_sources` JSON. The actual JSON shape may vary; source labels and provider-specific extraction still require testing against multiple episodes. Do not mark the extension stable until build and playback tests pass.
