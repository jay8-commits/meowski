package com.example.data.media

object MediaDomScripts {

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
            return url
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
            if (cleaned.indexOf('.m3u8') !== -1 || cleaned.indexOf('blob:') === 0) return;
            if (seen[cleaned]) return;
            seen[cleaned] = true;
            list.push({ url: cleaned, label: label || 'Video', type: type || 'video' });
          }

          try {
            var host = (window.location.hostname || '').toLowerCase();
            var title = (document.title || '').trim();
            var ogTitle = document.querySelector('meta[property="og:title"]');
            if (ogTitle && ogTitle.content) title = ogTitle.content.trim();
            var ogImage = document.querySelector('meta[property="og:image"]');
            var thumb = ogImage && ogImage.content ? decodeUrl(ogImage.content) : '';

            // 1. YouTube hydrated player response
            if ((host.indexOf('youtube.com') !== -1 || host.indexOf('youtu.be') !== -1) && window.ytInitialPlayerResponse) {
              var pr = window.ytInitialPlayerResponse;
              if (pr && pr.streamingData && ((pr.streamingData.formats && pr.streamingData.formats.length > 0) || (pr.streamingData.adaptiveFormats && pr.streamingData.adaptiveFormats.length > 0))) {
                dispatch({ ytPlayerResponse: pr });
                return;
              }
            }

            var candidates = [];
            var seen = {};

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

            // 4. Inline script / HTML patterns (Facebook, Instagram, TikTok, Pinterest, Threads)
            var html = document.documentElement ? document.documentElement.innerHTML : '';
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
              { re: /https:\/\/v\d*\.pinimg\.com\/videos\/[^"'\s\\]+\.mp4/g, label: 'Pin Video (MP4)', type: 'video' }
            ];

            patterns.forEach(function(p) {
              var match;
              while ((match = p.re.exec(html)) !== null) {
                var val = match[1] || match[0];
                addCandidate(candidates, seen, val, p.label, p.type);
              }
            });

            // Fallback to high-res image for Pinterest / Instagram / Threads photo posts
            if (candidates.length === 0 && thumb && (host.indexOf('pinterest.') !== -1 || host.indexOf('instagram.com') !== -1 || host.indexOf('threads.') !== -1)) {
              addCandidate(candidates, seen, thumb, 'Original Image', 'image');
            }

            if (candidates.length > 0) {
              dispatch({
                title: title,
                thumbnailUrl: thumb,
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
}
