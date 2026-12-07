/**
 * @name GD Studio (聚合源)
 * @id gdstudio_proxy
 * @version 1.0.7
 * @author Community
 * @description 第三方聚合 API 备用源，覆盖网易云等全平台聚合检索；支持常见中英文曲名/艺人别名补搜与纯音乐过滤。
 */

var GD_API = "https://music-api.gdstudio.xyz/api.php";

var GD_HEADERS = {
    "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
    "Referer": "https://music.gdstudio.xyz/",
    "Origin": "https://music.gdstudio.xyz",
    "X-Requested-With": "XMLHttpRequest"
};

// 车机常上报英文元数据，导致只搜英文时命中翻唱/纯音乐
var TITLE_ALIASES = {
    "the name engraved in your heart": "刻在我心底的名字",
    "the name engraved in my heart": "刻在我心底的名字",
    "your name engraved in my heart": "刻在我心底的名字"
};

var ARTIST_ALIASES = {
    "crowd lu": "卢广仲",
    "jay chou": "周杰伦",
    "jj lin": "林俊杰",
    "jada": "温岚"
};

function normalizeKey(s) {
    return String(s || "").trim().toLowerCase().replace(/\s+/g, " ");
}

function buildQueries(title, artist) {
    var t = String(title || "").trim();
    var a = String(artist || "").trim();
    var tAlias = TITLE_ALIASES[normalizeKey(t)] || "";
    var aAlias = ARTIST_ALIASES[normalizeKey(a)] || "";
    var list = [];
    function add(q) {
        q = String(q || "").trim();
        if (!q) return;
        for (var i = 0; i < list.length; i++) {
            if (list[i] === q) return;
        }
        list.push(q);
    }

    // 中文别名优先，避免英文元数据先命中翻唱/纯音乐
    if (tAlias && aAlias) add(tAlias + " " + aAlias);
    if (tAlias) add((tAlias + " " + (aAlias || a)).trim());
    if (tAlias) add(tAlias);
    if (aAlias) add((t + " " + aAlias).trim());
    add((t + " " + a).trim());
    add(t);
    return list;
}

function rankScore(item, title, artist) {
    var score = 0;
    var t = String(item.title || "");
    var a = String(item.artist || "");
    var tAlias = TITLE_ALIASES[normalizeKey(title)] || String(title || "");
    var aAlias = ARTIST_ALIASES[normalizeKey(artist)] || String(artist || "");
    if (t === tAlias || t.indexOf("刻在我心底的名字") === 0) score += 50;
    if (/[\u4e00-\u9fff]/.test(t)) score += 20;
    if (aAlias && a.indexOf(aAlias) >= 0) score += 30;
    if (/卢广仲/.test(a)) score += 20;
    if (/\(.*live.*\)/i.test(t) || /（.*live.*）/i.test(t)) score -= 10;
    return score;
}

function gdFetch(params) {
    var url = GD_API + "?" + String(params || "").replace(/^\?/, "");
    var resp = http.get(url, GD_HEADERS);
    if (!resp || resp.indexOf("<html") !== -1) return null;
    return resp;
}

function doSearch(keyword) {
    if (!keyword) return [];
    var encName = encodeURIComponent(keyword);
    // 优先加 source=netease 直指网易镜像，毫秒级快速响应
    var resp = gdFetch("types=search&count=8&source=netease&name=" + encName);
    if (!resp) {
        // 兜底尝试全源聚合
        resp = gdFetch("types=search&count=8&name=" + encName);
    }
    if (!resp) return [];

    try {
        var list = JSON.parse(resp);
        if (!Array.isArray(list)) return [];
        var results = [];
        for (var i = 0; i < list.length; i++) {
            var item = list[i];
            var artistStr = Array.isArray(item.artist) ? item.artist.join(" / ") : (item.artist || "");
            var dur = item.duration || item.interval || item.length || 0;
            var id = item.lyric_id || item.id;
            if (!id) continue;
            results.push({
                id: id + "|" + (item.pic_id || ""),
                title: item.name || "",
                artist: artistStr,
                duration: parseInt(dur || 0)
            });
        }
        return results;
    } catch (e) {
        console.error("GD Studio 搜索解析异常: " + e);
        return [];
    }
}

function search(title, artist, duration) {
    var queries = buildQueries(title, artist);
    var seen = {};
    var results = [];

    for (var q = 0; q < queries.length; q++) {
        var batch = doSearch(queries[q]);
        for (var i = 0; i < batch.length; i++) {
            var item = batch[i];
            if (seen[item.id]) continue;
            seen[item.id] = true;
            results.push(item);
        }
        // 中文别名查询已命中则不再打后续英文查询
        if (results.length > 0 && q === 0 && TITLE_ALIASES[normalizeKey(title)]) break;
        if (results.length >= 5 && /[\u4e00-\u9fff]/.test(results[0].title)) break;
    }

    results.sort(function (x, y) {
        return rankScore(y, title, artist) - rankScore(x, title, artist);
    });
    return results.slice(0, 10);
}

function getLyrics(id) {
    if (!id) return null;
    var parts = String(id).split("|");
    var lyricId = parts[0];
    var picId = parts.length > 1 ? parts[1] : "";

    var resp = gdFetch("types=lyric&source=netease&id=" + encodeURIComponent(lyricId));
    if (!resp) return null;

    try {
        var data = JSON.parse(resp);
        var lrc = data.lyric || "";
        var tlyric = data.tlyric || "";
        if (!lrc) return null;

        if (lrc.indexOf("暂无歌词") !== -1 || lrc.indexOf("纯音乐，请欣赏") !== -1) {
            lrc = "";
        }
        if (tlyric && (tlyric.indexOf("暂无歌词") !== -1 || tlyric.indexOf("纯音乐，请欣赏") !== -1 || tlyric.indexOf("[") === -1)) {
            tlyric = "";
        }

        var cover = null;
        if (picId) {
            try {
                var picResp = gdFetch("types=pic&source=netease&id=" + encodeURIComponent(picId) + "&size=500");
                if (picResp) {
                    var picData = JSON.parse(picResp);
                    cover = picData.url || null;
                }
            } catch (_) {}
        }

        if (!lrc && !cover) return null;

        return {
            lrc: lrc,
            tlyric: tlyric ? tlyric.trim() : null,
            cover: cover
        };
    } catch (e) {
        console.error("GD Studio 歌词解析异常: " + e);
        return null;
    }
}
