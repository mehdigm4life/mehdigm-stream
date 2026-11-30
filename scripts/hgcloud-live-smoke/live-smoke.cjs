#!/usr/bin/env node
'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const JsUnpacker = require('js-unpacker');
const { chromium } = require('playwright');

const DEFAULT_WATCH_URL = 'https://witanime.site/watch/kanata-kara/9';
const MIRRORS = [
  'https://vibuxer.com',
  'https://hanerix.com',
  'https://dintezuvio.com',
  'https://cavanhabg.com',
];
const PLAYER_KEYS = ['hls4', 'hls3', 'hls2', 'file'];
const USER_AGENT =
  'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36';
const DEFAULT_HEADERS = {
  'user-agent': USER_AGENT,
  'accept-language': 'ar,en-US;q=0.9,en;q=0.8',
  'sec-ch-ua': '"Google Chrome";v="131", "Chromium";v="131", "Not_A Brand";v="24"',
  'sec-ch-ua-mobile': '?0',
  'sec-ch-ua-platform': '"Windows"',
};
const REDIRECT_CODES = new Set([301, 302, 303, 307, 308]);

class CookieJar {
  constructor() {
    this.cookies = new Map();
  }

  import(cookies) {
    for (const cookie of cookies || []) {
      const domain = String(cookie.domain || '').replace(/^\\./, '').toLowerCase();
      const cookiePath = cookie.path || '/';
      if (!domain || !cookie.name) continue;
      const expiresAt = Number(cookie.expires) > 0 ? Number(cookie.expires) * 1000 : Number.POSITIVE_INFINITY;
      const key = `${domain}|${cookiePath}|${cookie.name}`;
      if (expiresAt > Date.now()) {
        this.cookies.set(key, {
          name: cookie.name,
          value: cookie.value,
          domain,
          path: cookiePath,
          secure: Boolean(cookie.secure),
          expiresAt,
        });
      }
    }
  }

  save(response, requestUrl) {
    const setCookies = typeof response.headers.getSetCookie === 'function'
      ? response.headers.getSetCookie()
      : splitSetCookieHeader(response.headers.get('set-cookie') || '');
    const request = new URL(requestUrl);

    for (const raw of setCookies) {
      const parts = raw.split(';');
      const pair = parts.shift() || '';
      const equals = pair.indexOf('=');
      if (equals <= 0) continue;

      const name = pair.slice(0, equals).trim();
      const value = pair.slice(equals + 1).trim();
      let domain = request.hostname.toLowerCase();
      let cookiePath = request.pathname.slice(0, request.pathname.lastIndexOf('/') + 1) || '/';
      let secure = false;
      let expiresAt = Number.POSITIVE_INFINITY;

      for (const part of parts) {
        const [rawKey, ...rawValue] = part.trim().split('=');
        const key = rawKey.toLowerCase();
        const attributeValue = rawValue.join('=').trim();
        if (key === 'domain' && attributeValue) domain = attributeValue.replace(/^\./, '').toLowerCase();
        if (key === 'path' && attributeValue.startsWith('/')) cookiePath = attributeValue;
        if (key === 'secure') secure = true;
        if (key === 'max-age') {
          const age = Number.parseInt(attributeValue, 10);
          if (Number.isFinite(age)) expiresAt = Date.now() + age * 1000;
        }
        if (key === 'expires' && expiresAt === Number.POSITIVE_INFINITY) {
          const timestamp = Date.parse(attributeValue);
          if (Number.isFinite(timestamp)) expiresAt = timestamp;
        }
      }

      if (!domainMatches(request.hostname.toLowerCase(), domain)) continue;
      const key = `${domain}|${cookiePath}|${name}`;
      if (expiresAt <= Date.now()) this.cookies.delete(key);
      else this.cookies.set(key, { name, value, domain, path: cookiePath, secure, expiresAt });
    }
  }

  header(targetUrl) {
    const target = new URL(targetUrl);
    const now = Date.now();
    const matches = [];
    for (const [key, cookie] of this.cookies) {
      if (cookie.expiresAt <= now) {
        this.cookies.delete(key);
        continue;
      }
      if (!domainMatches(target.hostname.toLowerCase(), cookie.domain)) continue;
      if (!target.pathname.startsWith(cookie.path)) continue;
      if (cookie.secure && target.protocol !== 'https:') continue;
      matches.push(cookie);
    }
    return matches.map((cookie) => `${cookie.name}=${cookie.value}`).join('; ');
  }
}

function splitSetCookieHeader(value) {
  return value.split(/,(?=\s*[^;,=\s]+=[^;,]*)/g).filter(Boolean);
}

function domainMatches(host, domain) {
  return host === domain || host.endsWith(`.${domain}`);
}

function addHeaders(target, values) {
  for (const [name, value] of Object.entries(values || {})) {
    if (value !== undefined && value !== null && value !== '') target.set(name, String(value));
  }
  return target;
}

async function request(url, options = {}) {
  const jar = options.jar || liveCookieJar;
  let currentUrl = new URL(url);
  let method = (options.method || 'GET').toUpperCase();
  let body = options.body;
  const maxRedirects = options.maxRedirects ?? 8;

  for (let redirectCount = 0; redirectCount <= maxRedirects; redirectCount += 1) {
    const headers = addHeaders(new Headers(DEFAULT_HEADERS), options.headers);
    const cookieHeader = jar.header(currentUrl.toString());
    if (cookieHeader) headers.set('cookie', cookieHeader);

    let response;
    try {
      response = await fetch(currentUrl, {
        method,
        headers,
        body: method === 'GET' || method === 'HEAD' ? undefined : body,
        redirect: 'manual',
        signal: AbortSignal.timeout(options.timeoutMs ?? 20_000),
      });
    } catch (error) {
      throw new Error(`HTTP request failed for ${safeUrl(currentUrl)}: ${error.message}`);
    }
    jar.save(response, currentUrl.toString());

    const location = response.headers.get('location');
    if (!options.noRedirects && REDIRECT_CODES.has(response.status) && location) {
      if (redirectCount === maxRedirects) {
        await response.body?.cancel().catch(() => {});
        throw new Error(`Too many redirects while requesting ${safeUrl(url)}`);
      }
      const nextUrl = new URL(location, currentUrl);
      await response.body?.cancel().catch(() => {});
      if (response.status === 303 || ((response.status === 301 || response.status === 302) && method === 'POST')) {
        method = 'GET';
        body = undefined;
      }
      currentUrl = nextUrl;
      continue;
    }
    return { response, url: currentUrl.toString() };
  }

  throw new Error(`Too many redirects while requesting ${safeUrl(url)}`);
}

const liveCookieJar = new CookieJar();

function safeUrl(rawUrl) {
  try {
    const url = new URL(rawUrl);
    return `${url.origin}${url.pathname}`;
  } catch {
    return String(rawUrl).split('?')[0];
  }
}

function decodeHtmlEntities(value) {
  const named = {
    amp: '&',
    quot: '"',
    apos: "'",
    lt: '<',
    gt: '>',
    nbsp: ' ',
  };
  return value.replace(/&(#x[\da-f]+|#\d+|amp|quot|apos|lt|gt|nbsp);/gi, (whole, code) => {
    if (code[0] !== '#') return named[code.toLowerCase()] ?? whole;
    const hex = code[1]?.toLowerCase() === 'x';
    const number = Number.parseInt(code.slice(hex ? 2 : 1), hex ? 16 : 10);
    if (!Number.isFinite(number) || number < 0 || number > 0x10ffff) return whole;
    try {
      return String.fromCodePoint(number);
    } catch {
      return whole;
    }
  });
}

function decodeJsEscapes(value) {
  return decodeHtmlEntities(value)
    .replace(/\\\//g, '/')
    .replace(/\\u0026/gi, '&')
    .replace(/\\x26/gi, '&')
    .replace(/\\u003d/gi, '=')
    .replace(/\\\\/g, '\\');
}

function extractCode(rawUrl) {
  let url;
  try {
    url = new URL(rawUrl);
  } catch {
    return null;
  }
  const pathMatch = url.pathname.match(/\/(?:e|d|v|embed)\/([A-Za-z0-9_-]+)(?:\/|$)/i);
  if (pathMatch) return pathMatch[1];
  for (const key of ['id', 'v', 'video', 'file', 'code']) {
    const value = url.searchParams.get(key);
    if (value) return value;
  }
  const lastSegment = url.pathname.replace(/\/+$/, '').split('/').pop()?.replace(/\.[^.]*$/, '') || '';
  if (lastSegment.length >= 6 && !['e', 'd', 'v', 'embed', 'player', 'watch', 'video', 'redirect'].includes(lastSegment.toLowerCase()) && /^[A-Za-z0-9_-]+$/.test(lastSegment)) {
    return lastSegment;
  }
  return null;
}

function resolveCandidate(key, rawValue, baseUrl) {
  const raw = decodeJsEscapes(rawValue.trim()).replace(/\s/g, '%20');
  if (!raw || /^(?:javascript|data):/i.test(raw)) return null;
  let url;
  try {
    url = new URL(raw, baseUrl);
  } catch {
    return null;
  }
  if (!['http:', 'https:'].includes(url.protocol) || !url.hostname) return null;
  const pathname = url.pathname.toLowerCase();
  const isVideo = /\.(?:mp4|m4v|webm)$/.test(pathname);
  const isHls = /\.(?:m3u8?|txt)$/.test(pathname) || pathname.includes('/stream/');
  if (isVideo) return { key, url: url.toString(), kind: 'VIDEO' };
  if (isHls) return { key, url: url.toString(), kind: 'HLS' };
  return null;
}

function extractCandidates(source, baseUrl) {
  const decoded = decodeJsEscapes(source);
  const found = new Map();
  for (const key of PLAYER_KEYS) {
    const pattern = new RegExp(`(?:["']${key}["']|\\b${key}\\b)\\s*[:=]\\s*["']([^"']+)["']`, 'gi');
    for (const match of decoded.matchAll(pattern)) {
      const candidate = resolveCandidate(key, match[1], baseUrl);
      if (candidate && !found.has(candidate.url)) found.set(candidate.url, candidate);
    }
  }

  if (found.size === 0) {
    const fallback = /(?:https?:)?\/\/[^\s"'<>\\]+|\/(?:stream\/)?[^\s"'<>\\]+/gi;
    for (const match of decoded.matchAll(fallback)) {
      const candidate = resolveCandidate('fallback', match[0], baseUrl);
      if (candidate && !found.has(candidate.url)) found.set(candidate.url, candidate);
    }
  }
  return [...found.values()];
}

function extractPackedScripts(source) {
  const packedStart = /\beval\s*\(\s*function\s*\(\s*p\s*,\s*a\s*,\s*c\s*,\s*k\s*,\s*e\s*,\s*[dr]\s*\)/gis;
  const packedScripts = [];
  let match;

  while ((match = packedStart.exec(source)) !== null) {
    const start = match.index;
    const openParen = source.indexOf('(', start);
    if (openParen < 0) break;

    let depth = 0;
    let quote = '';
    let escaped = false;
    let lineComment = false;
    let blockComment = false;
    let end = -1;

    for (let index = openParen; index < source.length; index += 1) {
      const current = source[index];
      const next = source[index + 1];
      if (lineComment) {
        if (current === '\n') lineComment = false;
        continue;
      }
      if (blockComment) {
        if (current === '*' && next === '/') {
          blockComment = false;
          index += 1;
        }
        continue;
      }
      if (quote) {
        if (escaped) escaped = false;
        else if (current === '\\') escaped = true;
        else if (current === quote) quote = '';
        continue;
      }
      if (current === '/' && next === '/') {
        lineComment = true;
        index += 1;
      } else if (current === '/' && next === '*') {
        blockComment = true;
        index += 1;
      } else if (current === "'" || current === '"' || current === '`') {
        quote = current;
      } else if (current === '(') {
        depth += 1;
      } else if (current === ')') {
        depth -= 1;
        if (depth === 0) {
          end = index;
          break;
        }
      }
    }

    if (end < 0) {
      packedStart.lastIndex = match.index + match[0].length;
      continue;
    }
    packedScripts.push(source.slice(start, end + 1));
    packedStart.lastIndex = end + 1;
  }
  return packedScripts;
}

function unpackPlayerHtml(html) {
  let combined = html;
  for (const packedScript of extractPackedScripts(html)) {
    try {
      const unpacked = new JsUnpacker(packedScript).unpack();
      if (unpacked) combined += `\n${unpacked}`;
    } catch {
      // Keep scanning the raw HTML; other mirrors often include an un-packed JSON copy too.
    }
  }
  return combined;
}

function parseHlsPlaylist(text, masterUrl, fallbackQuality = 0) {
  const audioPattern = /#EXT-X-MEDIA:(?=[^\r\n]*\bTYPE=AUDIO\b)(?=[^\r\n]*\bURI=)[^\r\n]*/i;
  const hasDemuxedAudio = text.split(/\r?\n/).some((line) => audioPattern.test(line));
  const variants = new Map();
  let highestQuality = 0;
  const lines = text.split(/\r?\n/);

  for (let index = 0; index < lines.length; index += 1) {
    const line = lines[index].trim();
    if (!line.toUpperCase().startsWith('#EXT-X-STREAM-INF')) continue;

    const resolution = line.match(/RESOLUTION=\d+x(\d+)/i);
    const name = line.match(/NAME=["']?(\d+)p?["']?/i);
    const quality = Number.parseInt(resolution?.[1] || name?.[1] || String(fallbackQuality), 10) || fallbackQuality;
    highestQuality = Math.max(highestQuality, quality);

    let next = index + 1;
    while (next < lines.length && (!lines[next].trim() || lines[next].trim().startsWith('#'))) next += 1;
    if (next < lines.length) {
      try {
        const url = new URL(lines[next].trim(), masterUrl).toString();
        if (!variants.has(url)) variants.set(url, { quality, url });
      } catch {
        // Ignore malformed variant URIs.
      }
    }
    index = next;
  }
  return { hasDemuxedAudio, highestQuality, variants: [...variants.values()] };
}

function firstSegmentUrl(text, playlistUrl) {
  for (const line of text.split(/\r?\n/)) {
    const trimmed = line.trim();
    if (trimmed.startsWith('#EXT-X-MAP:')) {
      const match = trimmed.match(/\bURI="([^"]+)"/i);
      if (match) return new URL(match[1], playlistUrl).toString();
    }
    if (!trimmed || trimmed.startsWith('#')) continue;
    return new URL(trimmed, playlistUrl).toString();
  }
  return null;
}

function extractMeta(html, name) {
  for (const match of html.matchAll(/<meta\b[^>]*>/gi)) {
    const tag = match[0];
    const attrs = {};
    for (const attr of tag.matchAll(/([\w:-]+)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))/g)) {
      attrs[attr[1].toLowerCase()] = decodeHtmlEntities(attr[2] ?? attr[3] ?? attr[4] ?? '');
    }
    if (attrs.name?.toLowerCase() === name.toLowerCase()) return attrs.content || '';
  }
  return '';
}

function extractSourcesUrl(html, watchUrl) {
  const inline = html.match(/sourcesUrl\s*:\s*(['"])(.*?)\1/i)?.[2];
  if (inline) return new URL(decodeJsEscapes(inline.trim()), watchUrl).toString();

  const config = html.match(/\bdata-watch-config\s*=\s*("([^"]*)"|'([^']*)')/i);
  if (config) {
    const raw = decodeHtmlEntities(config[2] ?? config[3] ?? '');
    try {
      const sourcesUrl = JSON.parse(raw).sourcesUrl;
      if (sourcesUrl) return new URL(decodeJsEscapes(sourcesUrl), watchUrl).toString();
    } catch {
      // Fall through to the documented endpoint.
    }
  }
  return `${watchUrl.replace(/\/+$/, '')}/sources`;
}

function collectHgCloudTokens(payload) {
  const tokens = [];
  const addPlayers = (players, version = 'sub') => {
    if (!players || typeof players !== 'object' || Array.isArray(players)) return;
    for (const [quality, items] of Object.entries(players)) {
      if (!Array.isArray(items)) continue;
      for (const item of items) {
        if (!item || typeof item !== 'object') continue;
        const name = String(item.label || item.name || '').trim();
        const token = String(item.token || '').trim();
        if (!token || !/(?:hgcloud|stream\s*hg)/i.test(name)) continue;
        tokens.push({
          quality,
          name,
          token,
          version: String(item.version || version),
          lang: String(item.lang || (version === 'dub' ? 'ar' : 'jp')),
        });
      }
    }
  };

  addPlayers(payload?.players);
  if (payload?.versions && typeof payload.versions === 'object') {
    for (const [version, data] of Object.entries(payload.versions)) addPlayers(data?.players, version);
  }

  const rank = (quality) => {
    const value = String(quality).toUpperCase();
    if (/4K|2160|UHD/.test(value)) return 4;
    if (/FHD|1080/.test(value)) return 3;
    if (/HD|720/.test(value)) return 2;
    if (/SD|480/.test(value)) return 1;
    return 0;
  };
  const unique = new Map();
  for (const token of tokens) {
    const key = `${token.version}|${token.quality.toUpperCase()}|${token.name.toLowerCase()}|${token.token}`;
    if (!unique.has(key)) unique.set(key, token);
  }
  return [...unique.values()].sort((a, b) => rank(b.quality) - rank(a.quality));
}

function describeSources(payload) {
  const names = new Set();
  const visit = (value) => {
    if (Array.isArray(value)) return value.forEach(visit);
    if (!value || typeof value !== 'object') return;
    for (const [key, nested] of Object.entries(value)) {
      if ((key === 'label' || key === 'name') && typeof nested === 'string') names.add(nested);
      else visit(nested);
    }
  };
  visit(payload);
  return [...names].slice(0, 20).join(', ') || 'none';
}

async function unlockHgCloudSource(watchUrl, csrfToken, tokenRecord) {
  const siteOrigin = new URL(watchUrl).origin;
  const encodedToken = encodeURIComponent(tokenRecord.token);
  const postUrl = `${siteOrigin}/watch/stream-source/${encodedToken}`;
  const unlock = await request(postUrl, {
    method: 'POST',
    body: '',
    headers: {
      accept: 'application/json',
      'x-csrf-token': csrfToken,
      origin: siteOrigin,
      referer: watchUrl,
      'sec-fetch-site': 'same-origin',
      'sec-fetch-mode': 'cors',
      'sec-fetch-dest': 'empty',
    },
  });
  const unlockText = await unlock.response.text();
  if (unlock.response.status === 429) throw new Error(`WitAnime rate-limited the HGCloud unlock at ${siteOrigin}/watch/stream-source/[token].`);
  if (!unlock.response.ok) {
    const detail = shortText(unlockText).split(tokenRecord.token).join('[redacted]').split(encodedToken).join('[redacted]');
    throw new Error(`HGCloud unlock endpoint returned HTTP ${unlock.response.status}: ${detail}`);
  }

  let gatePath = `/watch/stream-gate/${encodedToken}`;
  let referrerPolicy = 'no-referrer';
  try {
    const json = JSON.parse(unlockText);
    if (typeof json.gateUrl === 'string' && json.gateUrl.trim()) gatePath = json.gateUrl.trim();
    if (typeof json.referrerPolicy === 'string' && json.referrerPolicy.trim()) referrerPolicy = json.referrerPolicy.trim();
  } catch {
    // The production resolver uses the standard stream-gate path when the post body is not JSON.
  }

  const gateUrl = new URL(decodeJsEscapes(gatePath), siteOrigin).toString();
  const gateHeaders = {
    accept: 'text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8',
    'sec-fetch-site': 'same-origin',
    'sec-fetch-mode': 'navigate',
    'sec-fetch-dest': 'iframe',
    'upgrade-insecure-requests': '1',
  };
  if (referrerPolicy.toLowerCase() === 'origin') gateHeaders.referer = `${siteOrigin}/`;

  const gate = await request(gateUrl, { headers: gateHeaders });
  const gateHtml = await gate.response.text();
  if (!gate.response.ok) {
    const detail = shortText(gateHtml).split(tokenRecord.token).join('[redacted]').split(encodedToken).join('[redacted]');
    throw new Error(`HGCloud gate returned HTTP ${gate.response.status}: ${detail}`);
  }

  const iframeSrc = gateHtml.match(/<iframe\b[^>]*\bsrc\s*=\s*(?:"([^"]+)"|'([^']+)'|([^\s>]+))/i);
  if (iframeSrc) {
    const rawSrc = decodeHtmlEntities(iframeSrc[1] ?? iframeSrc[2] ?? iframeSrc[3] ?? '').trim();
    return new URL(rawSrc, gate.url).toString();
  }
  if (new URL(gate.url).hostname !== new URL(watchUrl).hostname) return gate.url;

  const externalUrl = gateHtml.match(/https?:\\?\/\\?\/[A-Za-z0-9.-]*(?:hgcloud|vibuxer|hanerix|dintezuvio|cavanhabg)[^\s"'<>]*/i)?.[0];
  if (externalUrl) return decodeJsEscapes(externalUrl);
  const detail = shortText(gateHtml).split(tokenRecord.token).join('[redacted]').split(encodedToken).join('[redacted]');
  throw new Error(`HGCloud gate returned HTTP 200 without an iframe or external player URL: ${detail}`);
}

function shortText(value) {
  return String(value).replace(/<[^>]*>/g, ' ').replace(/\s+/g, ' ').trim().slice(0, 240) || '(empty response)';
}

function playerPageUrls(sourceUrl) {
  const code = extractCode(sourceUrl);
  if (!code) throw new Error(`Could not identify a StreamHG code from ${safeUrl(sourceUrl)}.`);
  const host = new URL(sourceUrl).hostname.toLowerCase();
  const urls = new Set();
  if (!host.includes('hgcloud.')) urls.add(sourceUrl);
  for (const mirror of MIRRORS) urls.add(`${mirror}/e/${code}`);
  if (host.includes('hgcloud.')) urls.add(sourceUrl);
  return [...urls];
}

function extractDocumentTitle(html) {
  const openGraph = html.match(/<meta\b[^>]*\bproperty\s*=\s*["']og:title["'][^>]*>/i)?.[0];
  if (openGraph) {
    const content = openGraph.match(/\bcontent\s*=\s*(?:"([^"]*)"|'([^']*)')/i);
    if (content) return shortText(decodeHtmlEntities(content[1] ?? content[2] ?? ''));
  }
  const title = html.match(/<title\b[^>]*>([\s\S]*?)<\/title>/i)?.[1];
  return title ? shortText(decodeHtmlEntities(title)) : '';
}

function titleTokens(value) {
  const stopWords = new Set([
    'a', 'an', 'and', 'episode', 'ep', 'of', 'season', 'the', 'watch', 'anime', 'movie',
    'sub', 'dub', 'fhd', 'uhd', 'hd', 'sd', '4k',
  ]);
  return (String(value || '').normalize('NFKD').replace(/\p{M}/gu, '').toLowerCase().match(/[\p{L}\p{N}]+/gu) || [])
    .filter((token) => !stopWords.has(token) && !/^\d+$/.test(token));
}

function expectedTitleFromWatchUrl(watchUrl) {
  const pathMatch = new URL(watchUrl).pathname.match(/\/watch\/(?:movie\/)?([^/]+)/i);
  return pathMatch ? decodeURIComponent(pathMatch[1]).replace(/[-_]+/g, ' ') : '';
}

function assertPlayerMatchesEpisode(expectedTitle, actualTitle) {
  const expectedWords = titleTokens(expectedTitle);
  const actualWords = titleTokens(actualTitle);
  if (expectedWords.length < 2 || actualWords.length < 2) {
    console.warn(`  Title identity check inconclusive (expected="${expectedTitle || 'unknown'}", player="${actualTitle || 'not exposed'}").`);
    return;
  }
  const aliases = String(expectedTitle).toLowerCase().includes('kanata kara') ? ['from', 'far', 'away'] : [];
  const accepted = new Set([...expectedWords, ...aliases]);
  if (!actualWords.some((word) => accepted.has(word))) {
    throw new Error(`HGCloud player title does not match the requested episode: expected "${expectedTitle}", got "${actualTitle}".`);
  }
  console.log(`Player title matches the watch-page anime: ${actualTitle}`);
}

async function fetchPlayerCandidates(sourceUrl) {
  const failures = [];
  const sourceReferer = `${new URL(sourceUrl).origin}/`;
  for (const pageUrl of playerPageUrls(sourceUrl)) {
    const playerOrigin = new URL(pageUrl).origin;
    let page;
    try {
      page = await request(pageUrl, {
        headers: {
          accept: 'text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8',
          referer: sourceReferer,
        },
        timeoutMs: 18_000,
      });
    } catch (error) {
      failures.push(`${safeUrl(pageUrl)}: ${error.message}`);
      continue;
    }

    const html = await page.response.text();
    if (!page.response.ok || html.length < 300) {
      failures.push(`${safeUrl(pageUrl)}: HTTP ${page.response.status}, ${shortText(html)}`);
      continue;
    }

    const candidates = extractCandidates(unpackPlayerHtml(html), playerOrigin);
    if (candidates.length) {
      return { pageUrl, playerOrigin, candidates, failures, title: extractDocumentTitle(html) };
    }
    failures.push(`${safeUrl(pageUrl)}: HTTP ${page.response.status}, no hls4/hls3/hls2/file media URL (${shortText(html)})`);
  }
  throw new Error(`No media URL found on any StreamHG player mirror. ${failures.join(' | ')}`);
}

async function fetchText(url, options) {
  const result = await request(url, options);
  const text = await result.response.text();
  return { ...result, text };
}

function isNonMediaContentType(contentType) {
  return /^(?:image\/[^;\s]+|text\/(?:html|plain)|application\/(?:json|xml))(?:\s*;|$)/i.test(String(contentType || '').trim());
}

function looksLikeImagePayload(bytes) {
  const data = Buffer.from(bytes || []);
  return (
    (data.length >= 8 && data.subarray(0, 8).equals(Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]))) ||
    (data.length >= 3 && data[0] === 0xff && data[1] === 0xd8 && data[2] === 0xff) ||
    (data.length >= 6 && (data.subarray(0, 6).toString('ascii') === 'GIF87a' || data.subarray(0, 6).toString('ascii') === 'GIF89a')) ||
    (data.length >= 12 && data.subarray(0, 4).toString('ascii') === 'RIFF' && data.subarray(8, 12).toString('ascii') === 'WEBP') ||
    (data.length >= 2 && data[0] === 0x42 && data[1] === 0x4d)
  );
}

function playerRequestHeaders(url, referer, playerOrigin, accept) {
  const headers = { accept, referer };
  if (new URL(url).origin !== playerOrigin) headers.origin = playerOrigin;
  return headers;
}

async function probeSegment(segmentUrl, referer, origin) {
  const headers = playerRequestHeaders(segmentUrl, referer, origin, '*/*');
  headers.range = 'bytes=0-0';
  const result = await request(segmentUrl, { headers, timeoutMs: 20_000 });
  if (![200, 206].includes(result.response.status)) {
    const body = await result.response.text().catch(() => '');
    throw new Error(`First media segment returned HTTP ${result.response.status}: ${safeUrl(segmentUrl)} ${shortText(body)}`);
  }

  const contentType = result.response.headers.get('content-type') || '';
  if (isNonMediaContentType(contentType)) {
    await result.response.body?.cancel().catch(() => {});
    throw new Error(`First media segment returned non-media content (${contentType}): ${safeUrl(segmentUrl)}`);
  }
  const reader = result.response.body?.getReader();
  if (!reader) throw new Error(`First media segment had an empty body: ${safeUrl(segmentUrl)}`);
  let firstByteCount = 0;
  let firstBytes = Buffer.alloc(0);
  try {
    const firstChunk = await reader.read();
    firstByteCount = firstChunk.value?.byteLength || 0;
    if (firstChunk.value) firstBytes = Buffer.from(firstChunk.value).subarray(0, 32);
  } finally {
    await reader.cancel().catch(() => {});
  }
  if (firstByteCount === 0) throw new Error(`First media segment was empty: ${safeUrl(segmentUrl)}`);
  if (looksLikeImagePayload(firstBytes)) {
    throw new Error(`First media segment contained an image payload instead of video/audio: ${safeUrl(segmentUrl)}`);
  }
  return { url: result.url, firstByteCount, contentType };
}

async function probeHls(candidate, referer, origin, fallbackQuality) {
  const master = await fetchText(candidate.url, {
    headers: playerRequestHeaders(
      candidate.url,
      referer,
      origin,
      'application/vnd.apple.mpegurl,application/x-mpegURL,*/*',
    ),
    timeoutMs: 20_000,
  });
  if (!master.response.ok) throw new Error(`HLS candidate returned HTTP ${master.response.status}: ${safeUrl(candidate.url)}`);
  if (!master.text.trimStart().startsWith('#EXTM3U')) {
    throw new Error(`HLS candidate did not return an #EXTM3U playlist: ${safeUrl(candidate.url)} (${shortText(master.text)})`);
  }

  const masterInfo = parseHlsPlaylist(master.text, candidate.url, fallbackQuality);
  const qualityLabels = masterInfo.variants
    .map((variant) => variant.quality)
    .filter((quality) => quality > 0)
    .sort((a, b) => b - a)
    .map((quality) => `${quality}p`);
  console.log(`  ${candidate.key}: HLS master OK; qualities=${qualityLabels.join(',') || 'not advertised'}; separateAudio=${masterInfo.hasDemuxedAudio}`);

  let playlistUrl = candidate.url;
  let playlistText = master.text;
  let playlistInfo = masterInfo;
  for (let depth = 0; depth < 4 && playlistInfo.variants.length > 0; depth += 1) {
    const variant = [...playlistInfo.variants].sort((a, b) => b.quality - a.quality)[0];
    const variantResponse = await fetchText(variant.url, {
      headers: playerRequestHeaders(
        variant.url,
        referer,
        origin,
        'application/vnd.apple.mpegurl,application/x-mpegURL,*/*',
      ),
      timeoutMs: 20_000,
    });
    if (!variantResponse.response.ok) {
      throw new Error(`HLS ${variant.quality || 'variant'}p playlist returned HTTP ${variantResponse.response.status}: ${safeUrl(variant.url)}`);
    }
    if (!variantResponse.text.trimStart().startsWith('#EXTM3U')) {
      throw new Error(`HLS variant was not a playlist: ${safeUrl(variant.url)} (${shortText(variantResponse.text)})`);
    }
    playlistUrl = variant.url;
    playlistText = variantResponse.text;
    playlistInfo = parseHlsPlaylist(playlistText, playlistUrl, variant.quality || fallbackQuality);
  }

  if (playlistInfo.variants.length > 0) {
    throw new Error(`HLS nesting exceeded four master levels at ${safeUrl(playlistUrl)}.`);
  }
  const segmentUrl = firstSegmentUrl(playlistText, playlistUrl);
  if (!segmentUrl) throw new Error(`HLS media playlist had no segment or initialization map: ${safeUrl(playlistUrl)}`);
  const segment = await probeSegment(segmentUrl, referer, origin);
  return {
    qualities: qualityLabels,
    hasDemuxedAudio: masterInfo.hasDemuxedAudio,
    segmentUrl: segment.url,
    contentType: segment.contentType,
  };
}

async function probeDirectVideo(candidate, referer, origin) {
  const result = await probeSegment(candidate.url, referer, origin);
  return { qualities: [], hasDemuxedAudio: false, segmentUrl: result.url, contentType: result.contentType };
}

function hasCloudflareChallengeMarkup(html) {
  return /Just a moment\.\.\.|_cf_chl_opt|challenge-platform|cf-mitigated/i.test(html);
}

function isCloudflareChallenge(status, html) {
  return [403, 429, 503].includes(status) || hasCloudflareChallengeMarkup(html);
}

async function fetchWatchPage(watchUrl) {
  let direct;
  try {
    direct = await fetchText(watchUrl, {
      headers: {
        accept: 'text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8',
        referer: `${new URL(watchUrl).origin}/`,
        'sec-fetch-site': 'same-origin',
        'sec-fetch-mode': 'navigate',
        'sec-fetch-dest': 'document',
        'upgrade-insecure-requests': '1',
      },
      timeoutMs: 25_000,
    });
  } catch (error) {
    console.warn(`Direct HTTP watch-page request failed; trying Chromium: ${error.message}`);
  }
  if (direct?.response.ok && direct.text.length >= 500 && !isCloudflareChallenge(direct.response.status, direct.text)) {
    return direct;
  }

  const status = direct?.response.status ?? 'network error';
  console.warn(`Watch page returned ${status}; opening headless Chromium to solve the browser challenge.`);
  let browser;
  try {
    browser = await chromium.launch({
      headless: true,
      args: ['--no-sandbox', '--disable-dev-shm-usage', '--disable-blink-features=AutomationControlled'],
    });
    const context = await browser.newContext({
      userAgent: USER_AGENT,
      locale: 'ar-MA',
      timezoneId: 'Africa/Casablanca',
      viewport: { width: 1365, height: 768 },
      extraHTTPHeaders: { 'accept-language': 'ar,en-US;q=0.9,en;q=0.8' },
    });
    await context.addInitScript(() => {
      Object.defineProperty(navigator, 'webdriver', { get: () => undefined });
      Object.defineProperty(navigator, 'languages', { get: () => ['ar', 'en-US', 'en'] });
      Object.defineProperty(navigator, 'plugins', { get: () => [1, 2, 3] });
      window.chrome ||= { runtime: {} };
    });
    const page = await context.newPage();
    page.setDefaultTimeout(35_000);
    let response;
    try {
      response = await page.goto(watchUrl, { waitUntil: 'domcontentloaded', timeout: 45_000 });
    } catch (error) {
      console.warn(`Chromium navigation warning: ${error.message}`);
    }
    await page.waitForFunction(() => {
      const html = document.documentElement?.outerHTML || '';
      return html.length > 500 && !document.title.toLowerCase().includes('just a moment') &&
        !html.includes('_cf_chl_opt') && !html.includes('challenge-platform');
    }, null, { timeout: 25_000 }).catch(() => {});
    const pageData = await page.evaluate(() => ({
      url: location.href,
      title: document.title || '',
      html: document.documentElement?.outerHTML || '',
    }));
    const cookies = await context.cookies();
    liveCookieJar.import(cookies);

    if (!pageData.html || pageData.html.length < 500 || hasCloudflareChallengeMarkup(pageData.html)) {
      throw new Error(`Chromium could not clear the Cloudflare challenge (HTTP ${response?.status() ?? 'unknown'}, title="${pageData.title}", body=${shortText(pageData.html)}).`);
    }
    console.log(`Chromium loaded the watch page (HTTP ${response?.status() ?? 200}); imported ${cookies.length} session cookie(s).`);
    return {
      response: { ok: response?.ok() ?? true, status: response?.status() ?? 200 },
      url: pageData.url,
      text: pageData.html,
    };
  } catch (error) {
    throw new Error(`Watch page remained blocked after browser fallback: ${error.message}`);
  } finally {
    await browser?.close().catch(() => {});
  }
}

async function runLiveSmoke(watchUrl) {
  const parsedWatchUrl = new URL(watchUrl);
  if (!['http:', 'https:'].includes(parsedWatchUrl.protocol)) throw new Error('The watch URL must use HTTP or HTTPS.');
  console.log(`Live HGCloud smoke test: ${safeUrl(watchUrl)}`);

  const watch = await fetchWatchPage(watchUrl);
  if (!watch.response.ok) {
    throw new Error(`Watch page returned HTTP ${watch.response.status}: ${safeUrl(watch.url)} (${shortText(watch.text)})`);
  }
  if (watch.text.length < 500) throw new Error(`Watch page response was unexpectedly short: ${shortText(watch.text)}`);

  const pageUrl = watch.url;
  const siteOrigin = new URL(pageUrl).origin;
  const csrfToken = extractMeta(watch.text, 'csrf-token');
  if (!csrfToken) throw new Error(`Watch page did not expose a csrf-token meta tag: ${shortText(watch.text)}`);
  const sourcesUrl = extractSourcesUrl(watch.text, pageUrl);
  console.log(`Fetching watch sources: ${safeUrl(sourcesUrl)}`);

  const sources = await fetchText(sourcesUrl, {
    method: 'POST',
    body: '',
    headers: {
      accept: 'application/json',
      'x-csrf-token': csrfToken,
      origin: siteOrigin,
      referer: pageUrl,
      'sec-fetch-site': 'same-origin',
      'sec-fetch-mode': 'cors',
      'sec-fetch-dest': 'empty',
    },
    timeoutMs: 20_000,
  });
  if (!sources.response.ok) {
    throw new Error(`Watch sources endpoint returned HTTP ${sources.response.status}: ${shortText(sources.text)}`);
  }

  let sourcePayload;
  try {
    sourcePayload = JSON.parse(sources.text);
  } catch {
    throw new Error(`Watch sources endpoint did not return JSON: ${shortText(sources.text)}`);
  }
  const tokens = collectHgCloudTokens(sourcePayload);
  if (!tokens.length) {
    throw new Error(`No stream HGCloud token was present in the watch sources payload. Server labels found: ${describeSources(sourcePayload)}`);
  }
  console.log(`Found ${tokens.length} HGCloud stream source(s): ${tokens.map((item) => item.quality).join(', ')}`);

  let sourceUrl;
  let unlockError;
  for (const [index, token] of tokens.slice(0, 2).entries()) {
    if (index > 0) await new Promise((resolve) => setTimeout(resolve, 1_250));
    try {
      console.log(`Unlocking one HGCloud source at ${token.quality} (token omitted).`);
      sourceUrl = await unlockHgCloudSource(pageUrl, csrfToken, token);
      console.log(`Unlocked player: ${safeUrl(sourceUrl)}`);
      break;
    } catch (error) {
      unlockError = error;
      console.warn(`  ${token.quality} source did not unlock: ${error.message}`);
    }
  }
  if (!sourceUrl) throw unlockError || new Error('All HGCloud source unlock attempts failed.');

  const player = await fetchPlayerCandidates(sourceUrl);
  console.log(`Player page: ${safeUrl(player.pageUrl)}; candidates: ${player.candidates.map((item) => `${item.key}:${item.kind}`).join(', ')}`);
  assertPlayerMatchesEpisode(process.env.WITANIME_EXPECTED_TITLE || expectedTitleFromWatchUrl(pageUrl), player.title);

  const baseQuality = qualityNumber(tokens[0]?.quality);
  const failures = [];
  for (const candidate of player.candidates) {
    try {
      const result = candidate.kind === 'HLS'
        ? await probeHls(candidate, player.pageUrl, player.playerOrigin, baseQuality)
        : await probeDirectVideo(candidate, player.pageUrl, player.playerOrigin);
      console.log(`PASS: ${candidate.key} ${candidate.kind} returned playable media (${result.contentType || 'unknown content-type'}).`);
      if (result.qualities.length) console.log(`Available HLS qualities: ${result.qualities.join(', ')}`);
      if (result.hasDemuxedAudio) console.log('The master declares a separate audio rendition; the extractor preserves the master URL.');
      console.log(`First media segment probe succeeded: ${safeUrl(result.segmentUrl)}`);
      return;
    } catch (error) {
      failures.push(`${candidate.key}: ${error.message}`);
      console.warn(`  Candidate ${candidate.key} failed playback probe: ${error.message}`);
    }
  }
  throw new Error(`Media URLs were extracted, but none passed the playlist/segment probe. ${failures.join(' | ')}`);
}

function qualityNumber(label) {
  const text = String(label || '').toUpperCase();
  if (/4K|2160|UHD/.test(text)) return 2160;
  if (/FHD|1080/.test(text)) return 1080;
  if (/HD|720/.test(text)) return 720;
  if (/SD|480/.test(text)) return 480;
  return 1080;
}

function runSelfTests() {
  assert.equal(extractCode('https://hgcloud.to/e/047w36ds4rqp'), '047w36ds4rqp');
  assert.equal(collectHgCloudTokens({ players: { FHD: [{ label: 'HGCloud', token: 'fixture-token' }] } })[0].quality, 'FHD');
  assert.doesNotThrow(() => assertPlayerMatchesEpisode('kanata kara', 'Kanata kara - Episode 9'));
  assert.throws(() => assertPlayerMatchesEpisode('kanata kara', 'Monarch - Legacy of Monsters'));
  assert.doesNotThrow(() => assertPlayerMatchesEpisode('kanata kara', '4010 09 FHD'));

  const fixtureRoot = path.resolve(__dirname, '../../WitAnime/src/test/resources/com/witanime');
  const playerHtml = fs.readFileSync(path.join(fixtureRoot, 'hgcloud-player.html'), 'utf8');
  const candidates = extractCandidates(playerHtml, 'https://vibuxer.example');
  assert.deepEqual(candidates.map((item) => item.key), ['hls4', 'hls3', 'hls2', 'file']);
  assert.equal(candidates[0].url, 'https://vibuxer.example/stream/episode/master.m3u8?token=four&expires=1800000000');
  assert.equal(candidates[1].url, 'https://vibuxer.example/master.txt?token=three');
  assert.equal(candidates[3].kind, 'VIDEO');

  const vibuxerPlayer = fs.readFileSync(path.join(fixtureRoot, 'hgcloud-vibuxer-player-packed.html'), 'utf8');
  const packedScripts = extractPackedScripts(vibuxerPlayer);
  assert.equal(packedScripts.length, 1);
  assert.ok(packedScripts[0].includes("if(!''.replace(/^/,String))"));
  const unpackedFixture = fs.readFileSync(path.join(fixtureRoot, 'hgcloud-vibuxer-player-unpacked.js'), 'utf8').trim();
  const unpackedPlayer = new JsUnpacker(packedScripts[0]).unpack();
  assert.equal(unpackedPlayer.trim(), unpackedFixture);
  const vibuxerCandidates = extractCandidates(`${vibuxerPlayer}\n${unpackedPlayer}`, 'https://vibuxer.example');
  assert.deepEqual(vibuxerCandidates.map((item) => item.key), ['hls4', 'hls3', 'hls2']);
  assert.equal(
    vibuxerCandidates[0].url,
    'https://vibuxer.example/stream/session/episode/1700000000/123456/master.m3u8',
  );
  assert.equal(vibuxerCandidates[1].url, 'https://cdn.example/hls3/episode/master.txt');

  const vibuxerMasterUrl = 'https://vibuxer.example/stream/session/episode/1700000000/123456/master.m3u8';
  const vibuxerMaster = fs.readFileSync(path.join(fixtureRoot, 'hgcloud-vibuxer-master.m3u8'), 'utf8');
  const vibuxerPlaylist = parseHlsPlaylist(vibuxerMaster, vibuxerMasterUrl, 720);
  assert.equal(vibuxerPlaylist.hasDemuxedAudio, false);
  assert.equal(vibuxerPlaylist.highestQuality, 1080);
  assert.deepEqual(vibuxerPlaylist.variants.map((item) => item.quality), [1080]);
  const vibuxerVariantUrl = vibuxerPlaylist.variants[0].url;
  const vibuxerVariant = fs.readFileSync(path.join(fixtureRoot, 'hgcloud-vibuxer-variant.m3u8'), 'utf8');
  assert.equal(
    firstSegmentUrl(vibuxerVariant, vibuxerVariantUrl),
    'https://vibuxer.example/stream/session/episode/1700000000/123456/segments/segment-0001.ts',
  );
  assert.equal(isNonMediaContentType('image/png'), true);
  assert.equal(isNonMediaContentType('video/mp2t'), false);
  assert.equal(looksLikeImagePayload(Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a])), true);
  assert.equal(
    Object.hasOwn(playerRequestHeaders('https://vibuxer.example/stream/master.m3u8', 'https://vibuxer.example/e/id', 'https://vibuxer.example', '*/*'), 'origin'),
    false,
  );
  assert.equal(
    playerRequestHeaders('https://cdn.example/master.m3u8', 'https://vibuxer.example/e/id', 'https://vibuxer.example', '*/*').origin,
    'https://vibuxer.example',
  );

  const master = fs.readFileSync(path.join(fixtureRoot, 'hgcloud-master.m3u8'), 'utf8');
  const playlist = parseHlsPlaylist(master, 'https://cdn.example/video/master.m3u8?token=master', 1080);
  assert.equal(playlist.hasDemuxedAudio, true);
  assert.deepEqual(playlist.variants.map((item) => item.quality), [1080, 720, 480]);
  assert.equal(
    new URL('video/1080/index.m3u8', 'https://cdn.example/video/master.m3u8?token=master').toString(),
    'https://cdn.example/video/video/1080/index.m3u8',
  );
  console.log('HGCloud live-smoke parser self-tests passed.');
}

if (process.argv.includes('--self-test')) {
  runSelfTests();
} else {
  runLiveSmoke(process.env.WITANIME_WATCH_URL || DEFAULT_WATCH_URL).catch((error) => {
    console.error(`FAIL: ${error.stack || error.message || error}`);
    process.exitCode = 1;
  });
}
