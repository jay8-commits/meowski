package com.example.data.media

object MediaDomScripts {

    /**
     * Injected early (onPageStarted) to capture JSON API responses (Instagram/Facebook/Threads/TikTok)
     * and media stream URLs fetched dynamically via fetch() or XMLHttpRequest before <video> turns into blob:.
     */
    const val MEDIA_EARLY_HOOK_JS: String = """
        (function() {
          if (window.__gdEarlyHooked) return;
          window.__gdEarlyHooked = true;
          window.__gdSniffed = window.__gdSniffed || [];
          window.__gdSeenSniff = window.__gdSeenSniff || {};

          function decodeUrl(u) {
            return String(u || '')
              .replace(/\\u002F/gi, '/')
              .replace(/\\u0026/gi, '&')
              .replace(/\\u003D/gi, '=')
              .replace(/\\u0025/gi, '%')
              .replace(/\\\//g, '/')
              .replace(/&amp;/g, '&')
              .trim();
          }

          function pushUrl(raw, label, type) {
            var u = decodeUrl(raw);
            if (!u || u.indexOf('http') !== 0) return;
            var low = u.toLowerCase();
            if (low.indexOf('.m3u8') !== -1 || low.indexOf('blob:') === 0 || low.indexOf('ump=1') !== -1 || low.indexOf('sabr=1') !== -1) return;
            if (window.__gdSeenSniff[u]) return;
            window.__gdSeenSniff[u] = true;
            window.__gdSniffed.push({ url: u, label: label || 'MP4 HD (No Watermark)', type: type || 'video' });
          }

          function scanText(text) {
            if (!text || typeof text !== 'string' || text.length < 24) return;
            var patterns = [
              { re: /"browser_native_hd_url"\s*:\s*"([^"]+)"/g, label: 'HD Video (No Watermark)', type: 'video' },
              { re: /"playable_url_quality_hd"\s*:\s*"([^"]+)"/g, label: 'HD Video (No Watermark)', type: 'video' },
              { re: /"hd_src_no_ratelimit"\s*:\s*"([^"]+)"/g, label: 'HD Video (No Watermark)', type: 'video' },
              { re: /"hd_src"\s*:\s*"([^"]+)"/g, label: 'HD Video (No Watermark)', type: 'video' },
              { re: /"browser_native_sd_url"\s*:\s*"([^"]+)"/g, label: 'SD Video (No Watermark)', type: 'video' },
              { re: /"playable_url"\s*:\s*"([^"]+)"/g, label: 'MP4 Video (No Watermark)', type: 'video' },
              { re: /"sd_src"\s*:\s*"([^"]+)"/g, label: 'SD Video (No Watermark)', type: 'video' },
              { re: /"video_url"\s*:\s*"([^"]+)"/g, label: 'MP4 Video (No Watermark)', type: 'video' },
              { re: /"video_versions"\s*:\s*\[\s*\{[^}]*"url"\s*:\s*"([^"]+)"/g, label: 'HD Video (No Watermark)', type: 'video' },
              { re: /"(?:playAddr|downloadAddr)"\s*:\s*"([^"]+)"/g, label: 'TikTok Video (No Watermark)', type: 'video' },
              { re: /https?:\/\/v\d*\.pinimg\.com\/videos\/[^"'\s\\]+\.mp4/g, label: 'Pin Video (MP4)', type: 'video' },
              { re: /https?:\/\/video\.twimg\.com\/[^"'\s\\]+\.mp4[^"'\s\\]*/g, label: 'X Video (MP4)', type: 'video' }
            ];
            for (var i = 0; i < patterns.length; i++) {
              var p = patterns[i];
              var m;
              while ((m = p.re.exec(text)) !== null) {
                pushUrl(m[1] || m[0], p.label, p.type);
              }
            }
          }

          window.__gdScanText = scanText;
          window.__gdPushSniffed = pushUrl;

          var origFetch = window.fetch;
          if (origFetch) {
            window.fetch = function() {
              return origFetch.apply(this, arguments).then(function(resp) {
                try {
                  var ct = (resp.headers && resp.headers.get('content-type')) || '';
                  if (ct.indexOf('json') !== -1 || ct.indexOf('text') !== -1 || ct.indexOf('javascript') !== -1) {
                    resp.clone().text().then(scanText).catch(function(){});
                  }
                } catch (e) {}
                return resp;
              });
            };
          }

          var origOpen = XMLHttpRequest.prototype.open;
          var origSend = XMLHttpRequest.prototype.send;
          XMLHttpRequest.prototype.open = function(method, url) {
            this.__gdUrl = url;
            return origOpen.apply(this, arguments);
          };
          XMLHttpRequest.prototype.send = function() {
            this.addEventListener('load', function() {
              try {
                if (typeof this.responseText === 'string' && this.responseText.length < 3000000) {
                  scanText(this.responseText);
                }
              } catch (e) {}
            });
            return origSend.apply(this, arguments);
          };
        })();
    """

    /**
     * Extracts playable video/audio/image candidates from hydrated pages in WebView
     * and dispatches JSON to window.ThreadPressMediaBridge.postMediaExtraction(json).
     */
    const val MEDIA_DOM_EXTRACTION_JS: String = """
        (function() {
          if (window.__tpMediaRunning) return;
          window.__tpMediaRunning = true;

          function dispatch(obj) {
            window.__tpMediaRunning = false;
            if (window.ThreadPressMediaBridge && typeof window.ThreadPressMediaBridge.postMediaExtraction === 'function') {
              window.ThreadPressMediaBridge.postMediaExtraction(JSON.stringify(obj));
            }
          }

          function decodeUrl(url) {
            return String(url || '')
              .replace(/\\u002F/gi, '/')
              .replace(/\\u0026/gi, '&')
              .replace(/\\u003D/gi, '=')
              .replace(/\\u0025/gi, '%')
              .replace(/\\\//g, '/')
              .replace(/&amp;/g, '&')
              .trim();
          }

          function addCandidate(list, seen, url, label, type) {
            if (!url || typeof url !== 'string') return;
            var cleaned = decodeUrl(url);
            if (cleaned.indexOf('http://') !== 0 && cleaned.indexOf('https://') !== 0) return;
            var low = cleaned.toLowerCase();
            if (low.indexOf('.m3u8') !== -1 || low.indexOf('blob:') === 0 || low.indexOf('ump=1') !== -1 || low.indexOf('sabr=1') !== -1) return;
            if (seen[cleaned]) return;
            seen[cleaned] = true;
            list.push({ url: cleaned, label: label || 'MP4 Video', type: type || 'video' });
          }

          try {
            var host = (window.location.hostname || '').toLowerCase();
            var isYouTube = (host.indexOf('youtube.com') !== -1 || host.indexOf('youtu.be') !== -1);
            var title = (document.title || '').trim();
            var ogTitle = document.querySelector('meta[property="og:title"]');
            if (ogTitle && ogTitle.content) title = ogTitle.content.trim();
            var ogImage = document.querySelector('meta[property="og:image"]');
            var thumb = ogImage && ogImage.content ? decodeUrl(ogImage.content) : '';
            var pageOrigin = (window.location.origin && window.location.origin !== 'null') ? (window.location.origin + '/') : '';

            var candidates = [];
            var seen = {};

            // 1. Network/XHR-sniffed candidates first (handles PO-token YouTube & blob: MSE players on IG/FB/Threads/TikTok)
            if (Array.isArray(window.__gdSniffed)) {
              window.__gdSniffed.forEach(function(item) {
                if (item && item.url) {
                  addCandidate(candidates, seen, item.url, item.label || 'MP4 Video (No Watermark)', item.type || 'video');
                }
              });
            }

            // 2. Live DOM <video> and <source> tags
            document.querySelectorAll('video').forEach(function(v) {
              addCandidate(candidates, seen, v.currentSrc || v.src || v.getAttribute('src'), 'MP4 Video', 'video');
              v.querySelectorAll('source').forEach(function(s) {
                addCandidate(candidates, seen, s.src || s.getAttribute('src'), 'MP4 Video', 'video');
              });
            });

            // 3. OpenGraph video meta tags
            var ogSelectors = ['meta[property="og:video:secure_url"]', 'meta[property="og:video:url"]', 'meta[property="og:video"]'];
            ogSelectors.forEach(function(sel) {
              var m = document.querySelector(sel);
              if (m && m.content) {
                addCandidate(candidates, seen, m.content, 'Direct MP4', 'video');
              }
            });

            // 4. Inline script / HTML patterns (Facebook, Instagram, TikTok, Pinterest, Threads, X)
            if (!isYouTube) {
              var rawHtml = document.documentElement ? document.documentElement.innerHTML : '';
              var html = rawHtml
                .replace(/\\u002F/gi, '/')
                .replace(/\\u0026/gi, '&')
                .replace(/\\u003D/gi, '=')
                .replace(/\\u0025/gi, '%')
                .replace(/\\u003A/gi, ':')
                .replace(/\\\//g, '/');
              var patterns = [
                { re: /"browser_native_hd_url"\s*:\s*"([^"]+)"/g, label: 'HD Video (No Watermark)', type: 'video' },
                { re: /"playable_url_quality_hd"\s*:\s*"([^"]+)"/g, label: 'HD Video (No Watermark)', type: 'video' },
                { re: /"hd_src_no_ratelimit"\s*:\s*"([^"]+)"/g, label: 'HD Video (No Watermark)', type: 'video' },
                { re: /"hd_src"\s*:\s*"([^"]+)"/g, label: 'HD Video (No Watermark)', type: 'video' },
                { re: /"browser_native_sd_url"\s*:\s*"([^"]+)"/g, label: 'SD Video (No Watermark)', type: 'video' },
                { re: /"playable_url"\s*:\s*"([^"]+)"/g, label: 'MP4 Video (No Watermark)', type: 'video' },
                { re: /"sd_src"\s*:\s*"([^"]+)"/g, label: 'SD Video (No Watermark)', type: 'video' },
                { re: /"video_url"\s*:\s*"([^"]+)"/g, label: 'MP4 Video (No Watermark)', type: 'video' },
                { re: /"video_versions"\s*:\s*\[\s*\{[^}]*"url"\s*:\s*"([^"]+)"/g, label: 'HD Video (No Watermark)', type: 'video' },
                { re: /"(?:playAddr|downloadAddr)"\s*:\s*"([^"]+)"/g, label: 'TikTok Video (No Watermark)', type: 'video' },
                { re: /https:\/\/v\d*\.pinimg\.com\/videos\/[^"'\s\\]+\.mp4(?:\?[^"'\s\\]*)?/g, label: 'Pin Video (MP4)', type: 'video' },
                { re: /https:\/\/video\.twimg\.com\/[^"'\s\\]+\.mp4[^"'\s\\]*/g, label: 'X Video (MP4)', type: 'video' }
              ];

              patterns.forEach(function(p) {
                var match;
                while ((match = p.re.exec(html)) !== null) {
                  var val = match[1] || match[0];
                  addCandidate(candidates, seen, val, p.label, p.type);
                }
              });
            }

            // 5. Auto-dismiss consent overlays & auto-play muted video so MSE / videoplayback fires
            window.__gdYtTicks = (window.__gdYtTicks || 0) + 1;
            if (isYouTube) {
              var consentBtn = document.querySelector('form[action*="consent"] button, button[aria-label*="Accept all"], button[aria-label*="Reject all"]');
              if (consentBtn && typeof consentBtn.click === 'function') {
                try { consentBtn.click(); } catch (e) {}
              }
            }
            if (candidates.length === 0 || (isYouTube && window.__gdYtTicks < 4)) {
              var vids = document.querySelectorAll('video');
              for (var k = 0; k < vids.length; k++) {
                try { vids[k].muted = true; vids[k].play(); } catch (e) {}
              }
              var playBtn = document.querySelector('.ytp-large-play-button, button[aria-label*="Play"], .player-control-play-pause-icon');
              if (playBtn && typeof playBtn.click === 'function') {
                try { playBtn.click(); } catch (e) {}
              }
            }

            // 6. On YouTube, wait briefly for BOTH video & audio videoplayback requests before fallback
            if (isYouTube && window.__gdYtTicks >= 4 && candidates.length === 0 && window.ytInitialPlayerResponse) {
              var pr = window.ytInitialPlayerResponse;
              var sd = pr && pr.streamingData;
              var hasDirectUrl = sd && (
                (Array.isArray(sd.formats) && sd.formats.some(function(f){ return f && typeof f.url === 'string' && f.url.indexOf('http') === 0; })) ||
                (Array.isArray(sd.adaptiveFormats) && sd.adaptiveFormats.some(function(f){ return f && typeof f.url === 'string' && f.url.indexOf('http') === 0; }))
              );
              if (hasDirectUrl) {
                dispatch({ ytPlayerResponse: pr, userAgent: navigator.userAgent, referer: pageOrigin });
                return;
              }
            }

            // For non-YouTube or when YouTube already has both video + audio (or enough ticks passed)
            var readyToDispatch = candidates.length > 0 && (!isYouTube || window.__gdYtTicks >= 3);
            if (!readyToDispatch && candidates.length === 0 && thumb && (host.indexOf('pinterest.') !== -1 || host.indexOf('instagram.com') !== -1 || host.indexOf('threads.') !== -1)) {
              addCandidate(candidates, seen, thumb, 'Original Image', 'image');
              readyToDispatch = candidates.length > 0;
            }

            if (readyToDispatch) {
              dispatch({
                title: title,
                thumbnailUrl: thumb,
                userAgent: navigator.userAgent,
                referer: pageOrigin,
                candidates: candidates
              });
              return;
            }

            dispatch({ empty: true });
          } catch (e) {
            dispatch({ error: 'Media extraction failed: ' + (e && e.message ? e.message : 'Unknown') });
          }
        })();
    """

    /**
     * Harvests multiple video links & direct MP4 streams from profile/channel/feed/web pages
     * and dispatches JSON to window.GizmoHarvesterBridge.postHarvest(json).
     */
    const val HARVESTER_SCRAPE_JS: String = """
        (function() {
          function decodeUrl(url) {
            return String(url || '')
              .replace(/\\u002F/gi, '/')
              .replace(/\\u0026/gi, '&')
              .replace(/\\u003D/gi, '=')
              .replace(/\\u0025/gi, '%')
              .replace(/\\\//g, '/')
              .replace(/&amp;/g, '&')
              .trim();
          }

          function absUrl(raw) {
            try {
              var cleaned = decodeUrl(raw);
              if (!cleaned) return '';
              if (cleaned.indexOf('blob:') === 0 || cleaned.indexOf('javascript:') === 0) return '';
              return new URL(cleaned, window.location.href).href;
            } catch (e) {
              return '';
            }
          }

          try {
            var results = [];
            var seen = {};
            var host = (window.location.hostname || '').toLowerCase();

            function addItem(url, directUrl, title, thumb, duration) {
              var u = absUrl(url);
              var d = directUrl ? absUrl(directUrl) : '';
              var key = u || d;
              if (!key || seen[key]) return;
              seen[key] = true;
              results.push({
                sourceUrl: u || d,
                directMediaUrl: d || '',
                title: (title || '').replace(/\s+/g, ' ').trim().slice(0, 120) || 'Scraped Video',
                thumbnailUrl: thumb ? absUrl(thumb) : '',
                durationLabel: duration || ''
              });
            }

            // 1. Sniffed network direct MP4 streams
            if (Array.isArray(window.__gdSniffed)) {
              window.__gdSniffed.forEach(function(s, idx) {
                if (s && s.url && s.type !== 'image') {
                  addItem(s.url, s.url, (document.title || 'Video') + ' #' + (idx + 1), '', '');
                }
              });
            }

            // 2. Direct <video> elements on page
            document.querySelectorAll('video').forEach(function(v, idx) {
              var src = v.currentSrc || v.src || v.getAttribute('src');
              if (!src) {
                var sEl = v.querySelector('source[src]');
                if (sEl) src = sEl.getAttribute('src');
              }
              if (src && src.indexOf('http') === 0 && src.indexOf('.m3u8') === -1) {
                var poster = v.getAttribute('poster') || '';
                addItem(src, src, v.getAttribute('aria-label') || v.title || ('Embedded Video ' + (idx + 1)), poster, '');
              }
            });

            // 3. Video post anchors across YouTube, TikTok, Instagram, Facebook, Pinterest, X, Reddit, Vimeo, or direct .mp4 links
            var videoPathRe = /(\/watch\?v=|youtube\.com\/shorts\/|youtu\.be\/|tiktok\.com\/@[^\/]+\/video\/|instagram\.com\/(?:reel|reels|p|tv)\/|facebook\.com\/(?:reel|watch|[^\/]+\/videos)\/|fb\.watch\/|pinterest\.com\/pin\/|x\.com\/[^\/]+\/status\/|twitter\.com\/[^\/]+\/status\/|reddit\.com\/r\/[^\/]+\/comments\/|vimeo\.com\/\d+|streamable\.com\/[A-Za-z0-9]+|\.(?:mp4|webm|mov|m4v)(?:\?|$))/i;

            document.querySelectorAll('a[href]').forEach(function(a) {
              var href = absUrl(a.getAttribute('href'));
              if (!href || !videoPathRe.test(href)) return;
              var imgEl = a.querySelector('img');
              var thumb = imgEl ? (imgEl.getAttribute('src') || imgEl.getAttribute('data-src') || '') : '';
              var label = a.getAttribute('title') || a.getAttribute('aria-label') || (imgEl && imgEl.getAttribute('alt')) || a.innerText || '';
              if (!label && a.parentElement) {
                var heading = a.parentElement.querySelector('h1,h2,h3,h4,span[id*="video-title"],#video-title');
                if (heading) label = heading.innerText || '';
              }
              var isDirectMp4 = /\.(?:mp4|m4v)(?:\?|$)/i.test(href);
              addItem(href, isDirectMp4 ? href : '', label, thumb, '');
            });

            var payload = {
              pageTitle: (document.title || host || 'Scraped Page').trim(),
              pageUrl: window.location.href,
              items: results
            };
            if (window.GizmoHarvesterBridge && typeof window.GizmoHarvesterBridge.postHarvest === 'function') {
              window.GizmoHarvesterBridge.postHarvest(JSON.stringify(payload));
            }
          } catch (e) {}
        })();
    """
}
