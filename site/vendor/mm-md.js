/* MicMask 手册 Markdown 渲染：与首页 index.html 里「使用手册」的渲染代码相同（复制自那里，改动请两处同步），
   供 /desktop/manual（电脑版手册）使用。window.MMMD.render(md, base) → { html, toc: [{id, html}] } */
(function () {
  var BASE_WEB = "https://github.com/Taocrypt/MicMask/blob/main/docs/";

        function esc(s) {
          return String(s).replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;").replace(/"/g, "&quot;").replace(/'/g, "&#39;");
        }
        function safeUrl(u) {
          u = u.trim().replace(/^<|>$/g, "");
          if (/^(https?:|mailto:)/i.test(u)) return u;
          if (/^#/.test(u)) return u;
          if (/^[a-z][a-z0-9+.-]*:/i.test(u)) return "";
          try { return new URL(u, BASE_WEB).href; } catch (e) { return ""; }
        }
        function inline(src) {
          var codes = [];
          var s = src.replace(/`([^`]+)`/g, function (_, c) { codes.push(c); return "\u0000" + (codes.length - 1) + "\u0000"; });
          var links = [];
          s = s.replace(/!?\[([^\]]*)\]\(([^)\s]+)(?:\s+"[^"]*")?\)/g, function (_, text, url) {
            links.push({ text: text, url: safeUrl(url) });
            return "\u0001" + (links.length - 1) + "\u0001";
          });
          s = esc(s);
          s = fmt(s);
          s = s.replace(/\u0001(\d+)\u0001/g, function (_, i) {
            var l = links[+i];
            var t = fmt(esc(l.text || l.url));
            if (!l.url) return t;
            if (l.url.charAt(0) === "#") return '<a href="' + esc(l.url) + '">' + t + "</a>";
            return '<a href="' + esc(l.url) + '" target="_blank" rel="noopener noreferrer">' + t + "</a>";
          });
          s = s.replace(/\u0000(\d+)\u0000/g, function (_, i) { return "<code>" + esc(codes[+i]) + "</code>"; });
          return s;
        }
        function fmt(s) {
          return s
            .replace(/\*\*([^*]+)\*\*/g, "<strong>$1</strong>")
            .replace(/__([^_]+)__/g, "<strong>$1</strong>")
            .replace(/(^|[^*])\*([^*\s][^*]*)\*/g, "$1<em>$2</em>")
            .replace(/(^|[^\w_])_([^_\s][^_]*)_(?!\w)/g, "$1<em>$2</em>");
        }
        var reList = /^(\s*)([-*+]|\d+[.)])\s+(.*)$/;
        var reHr = /^\s{0,3}([-*_])(\s*\1){2,}\s*$/;
        var reHead = /^\s{0,3}(#{1,6})\s+(.*?)\s*#*\s*$/;
        var reFence = /^\s*(```|~~~)/;
        function splitRow(line) {
          var t = line.trim().replace(/^\|/, "").replace(/\|$/, "");
          return t.split(/(?<!\\)\|/).map(function (c) { return c.trim().replace(/\\\|/g, "|"); });
        }
        function isTableSep(line) { return /^\s*\|?\s*:?-{2,}:?\s*(\|\s*:?-{2,}:?\s*)*\|?\s*$/.test(line || ""); }
        function startsBlock(line, next) {
          return reFence.test(line) || reHead.test(line) || reHr.test(line) || /^\s*>/.test(line) || reList.test(line) || (line.indexOf("|") >= 0 && isTableSep(next));
        }
        var h2s = [];
        function blocks(lines) {
          var out = [], i = 0;
          while (i < lines.length) {
            var line = lines[i], m;
            if (!line.trim()) { i++; continue; }
            if ((m = line.match(reFence))) {
              var fence = m[1], code = [];
              i++;
              while (i < lines.length && lines[i].trim().indexOf(fence) !== 0) { code.push(lines[i]); i++; }
              i++;
              out.push("<pre><code>" + esc(code.join("\n")) + "</code></pre>");
              continue;
            }
            if ((m = line.match(reHead))) {
              var lvl = Math.min(m[1].length, 4), html = inline(m[2]);
              if (lvl === 2) {
                var id = "manual-sec-" + (h2s.length + 1);
                h2s.push({ id: id, html: html });
                out.push('<h2 id="' + id + '">' + html + "</h2>");
              } else out.push("<h" + lvl + ">" + html + "</h" + lvl + ">");
              i++;
              continue;
            }
            if (reHr.test(line)) { out.push("<hr />"); i++; continue; }
            if (/^\s*>/.test(line)) {
              var q = [];
              while (i < lines.length && lines[i].trim() && (/^\s*>/.test(lines[i]) || !startsBlock(lines[i], lines[i + 1]))) {
                q.push(lines[i].replace(/^\s*>\s?/, ""));
                i++;
              }
              out.push("<blockquote>" + blocks(q) + "</blockquote>");
              continue;
            }
            if (line.indexOf("|") >= 0 && isTableSep(lines[i + 1])) {
              var head = splitRow(line);
              var aligns = splitRow(lines[i + 1]).map(function (c) { return /:$/.test(c) ? (/^:/.test(c) ? "center" : "right") : ""; });
              i += 2;
              var t = '<div class="x-md-table"><table><thead><tr>';
              head.forEach(function (c, k) { t += "<th" + (aligns[k] ? ' style="text-align:' + aligns[k] + '"' : "") + ">" + inline(c) + "</th>"; });
              t += "</tr></thead><tbody>";
              while (i < lines.length && lines[i].trim() && lines[i].indexOf("|") >= 0) {
                var cells = splitRow(lines[i]);
                t += "<tr>";
                head.forEach(function (_, k) { t += "<td" + (aligns[k] ? ' style="text-align:' + aligns[k] + '"' : "") + ">" + inline(cells[k] || "") + "</td>"; });
                t += "</tr>";
                i++;
              }
              out.push(t + "</tbody></table></div>");
              continue;
            }
            if ((m = line.match(reList))) {
              var baseIndent = m[1].length, ordered = /\d/.test(m[2]);
              var start = ordered ? parseInt(m[2], 10) : 1;
              var items = [], cur = null;
              while (i < lines.length) {
                var l = lines[i], lm = l.match(reList);
                if (lm && lm[1].length <= baseIndent + 1 && /\d/.test(lm[2]) === ordered) {
                  cur = [lm[3]];
                  items.push(cur);
                  i++;
                  continue;
                }
                if (lm && lm[1].length <= baseIndent + 1) break;
                if (!l.trim()) {
                  var nx = lines[i + 1];
                  if (nx && (/^\s{2,}/.test(nx) || (reList.test(nx) && nx.match(reList)[1].length <= baseIndent + 1 && /\d/.test(nx.match(reList)[2]) === ordered))) { cur.push(""); i++; continue; }
                  break;
                }
                var ind = l.match(/^\s*/)[0].length;
                if (ind > baseIndent) { cur.push(l.slice(Math.min(ind, baseIndent + 2 + (ordered ? 1 : 0)))); i++; continue; }
                if (startsBlock(l, lines[i + 1])) break;
                cur.push(l.trim());
                i++;
              }
              var tag = ordered ? "ol" : "ul";
              var lh = "<" + tag + (ordered && start !== 1 ? ' start="' + start + '"' : "") + ">";
              items.forEach(function (it) {
                var first = [], k = 0;
                while (k < it.length && it[k].trim() && !(k > 0 && startsBlock(it[k], it[k + 1]))) { first.push(it[k].trim()); k++; }
                var task = first[0] && first[0].match(/^\[([ xX])\]\s+(.*)$/);
                if (task) first[0] = (task[1] === " " ? "☐ " : "☑ ") + task[2];
                lh += "<li>" + inline(first.join(" ")) + (k < it.length ? blocks(it.slice(k)) : "") + "</li>";
              });
              out.push(lh + "</" + tag + ">");
              continue;
            }
            var p = [];
            while (i < lines.length && lines[i].trim() && !(p.length && startsBlock(lines[i], lines[i + 1]))) { p.push(lines[i].trim()); i++; }
            out.push("<p>" + p.map(inline).join("<br />") + "</p>");
          }
          return out.join("\n");
        }


  window.MMMD = {
    render: function (md, base) {
      if (base) BASE_WEB = base;
      h2s = [];
      var html = blocks(String(md).replace(/\r\n?/g, "\n").replace(/<!--[\s\S]*?-->/g, "").split("\n"));
      return { html: html, toc: h2s.slice() };
    }
  };
})();
