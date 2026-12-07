# Anime4Up video-provider coverage

The provider inventory below was derived with Python 3 from the full 136-entry
`Anime4up-providers.har` capture. Opaque media IDs and signed URLs are deliberately
omitted from this report.

## Resolved provider inventory

| Provider / route | HAR evidence | Anime4Up handling |
| --- | --- | --- |
| UQload | A4SL playback response points to `uqload.vc`; captured HLS segments use `strm9.uqload.vc` | Dedicated UQload extractor; the CDN subdomain is part of the same provider. |
| MegaMax | A4SL playback response points to `megamax.me` | Existing MegaMax extractor resolves the mirror list below. |
| EarnVids | MegaMax driver `earnvids`, host `morencius.com` | Existing EarnVids extractor. |
| LuluStream | MegaMax driver `lulustream`, host `lulustream.com`; the captured embed redirects to `lplaygo.com` | Existing LuluStream extractor follows the provider redirect and supports its known host aliases. |
| Mixdrop | MegaMax driver `mixdrop`, host `mixdrop.ag`; captured traffic redirects to `mxdrop.click` | Existing Mixdrop extractor handles both domains. |
| SaveFiles | MegaMax driver `savefiles`, host `savefiles.com` | Existing SaveFiles extractor. |
| Byse | MegaMax driver `byse`, host `byseraguci.com` | Existing Byse extractor. |
| FileServe | MegaMax driver `Fileserve`, host `fileserve.com` | New dedicated parser handles normal HTML5/JWPlayer HLS or direct-video sources; the captured page itself did not expose a playable source (see below). |

MegaMax's response contains six unique mirror-driver names. Its repeated rows represent
quality/mirror entries for those drivers, not additional provider products.

## FileServe capture limitation

The HAR's FileServe embed returned HTTP 200 with the body `Video mod is disabled` (30
bytes) and no media source. The plugin now routes FileServe through a dedicated extractor
instead of dropping the host. That extractor only emits ordinary media URLs when a player
page exposes them; it does not bypass disabled-player states, countdowns, or captchas. The
recorded FileServe item therefore correctly yields no link until the provider serves a
playable source.

## Hosts that are not separate providers

`cdn-tnmr.org`, `acek-cdn.com`, and `mxcontent.net` served media segments/files in the
capture. They are delivery/CDN hosts consumed by the provider player, not independent
embed pages requiring separate extractors. The Anime4Up A4SL endpoint is the site's
same-origin resolver, not a video provider. Static assets, analytics, and CAPTCHA resources
are likewise excluded from the provider list.

MEGA support from the earlier release is retained, but `mega.nz` is not counted as a
provider found in this HAR's playback responses.
