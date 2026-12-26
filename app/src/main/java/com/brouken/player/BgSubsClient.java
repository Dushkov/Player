package com.brouken.player;

import java.io.IOException;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** HTTP client for the bgsubs server (/search, /files, /download). Blocking: call it off the UI thread. */
final class BgSubsClient {

    private static final int MAX_SUBTITLE_BYTES = 2_000_000;

    private final String server;
    private final String token;
    private final OkHttpClient http;
    private volatile Call currentCall;

    BgSubsClient(String server, String token, OkHttpClient http) {
        this.server = server == null ? "" : server.trim();  // normalized only in serverUrl(); doing it twice turns "http://" into host "http"
        this.token = token == null ? "" : token.trim();
        this.http = http.newBuilder().callTimeout(30, TimeUnit.SECONDS).build();
    }

    SearchResponse search(BgSubsQuery query) throws BgSubsException {
        checkConfigured();
        SearchResponse response = parse(get(checkedSearchUrl(query)));
        if (query.year != null && response.results.isEmpty() && response.errors.isEmpty()) {
            // "Blade Runner 2049" was read as year 2049; try the whole title without a year
            BgSubsQuery fallback = query.withoutYear(query.title + " " + query.year);
            response = parse(get(checkedSearchUrl(fallback)));
        }
        return response;
    }

    List<FileEntry> files(String id) throws BgSubsException {
        HttpUrl url = base().newBuilder().addPathSegment("files").addPathSegment(id).build();
        try {
            return parseFiles(new String(get(url), "UTF-8"));
        } catch (JSONException | IOException e) {
            throw new BgSubsException(BgSubsException.Kind.SERVER, "invalid server response");
        }
    }

    byte[] download(String id, int n) throws BgSubsException {
        HttpUrl url = base().newBuilder().addPathSegment("download").addPathSegment(id)
                .addPathSegment(String.valueOf(n)).build();
        return get(url);
    }

    /** Asks for a one-time phone upload page; resultId is null for a file from any site. */
    Upload startUpload(String title, String resultId) throws BgSubsException {
        HttpUrl url = base().newBuilder().addPathSegment("upload").build();
        try {
            JSONObject request = new JSONObject().put("title", title);
            if (resultId != null) request.put("result_id", resultId);
            JSONObject o = new JSONObject(new String(send(url,
                    RequestBody.create(request.toString(), MediaType.get("application/json; charset=utf-8"))), "UTF-8"));
            Upload upload = new Upload();
            upload.token = o.getString("token");
            upload.id = o.getString("id");
            upload.qr = o.getString("qr");
            return upload;
        } catch (JSONException | IOException e) {
            throw new BgSubsException(BgSubsException.Kind.SERVER, "invalid server response");
        }
    }

    /** True once the phone has sent the file; NOT_FOUND when the code has expired. */
    boolean uploadReady(String token) throws BgSubsException {
        HttpUrl url = base().newBuilder().addPathSegment("upload").addPathSegment(token).build();
        try {
            return "ready".equals(new JSONObject(new String(get(url), "UTF-8")).optString("status"));
        } catch (JSONException | IOException e) {
            throw new BgSubsException(BgSubsException.Kind.SERVER, "invalid server response");
        }
    }

    /** Info screen for what is playing: rating, awards, plot, cast, recommendations. */
    BgSubsInfo info(BgSubsQuery query) throws BgSubsException {
        HttpUrl.Builder b = base().newBuilder().addPathSegment("info").addQueryParameter("q", query.title);
        if (query.year != null) b.addQueryParameter("year", String.valueOf(query.year));
        if (query.season != null) b.addQueryParameter("season", String.valueOf(query.season));
        if (query.episode != null) b.addQueryParameter("episode", String.valueOf(query.episode));
        return parseInfo(get(b.build()));
    }

    /** Info screen for a recommended title ("movie" or "tv"). */
    BgSubsInfo titleInfo(String kind, int tmdbId) throws BgSubsException {
        HttpUrl url = base().newBuilder().addPathSegment("info").addPathSegment("title")
                .addPathSegment(kind).addPathSegment(String.valueOf(tmdbId)).build();
        return parseInfo(get(url));
    }

    BgSubsInfo.Bio person(int id) throws BgSubsException {
        HttpUrl url = base().newBuilder().addPathSegment("info").addPathSegment("person")
                .addPathSegment(String.valueOf(id)).build();
        try {
            return BgSubsInfo.Bio.parse(new String(get(url), "UTF-8"));
        } catch (JSONException | IOException e) {
            throw new BgSubsException(BgSubsException.Kind.SERVER, "invalid server response");
        }
    }

    /**
     * A poster or actor photo (from TMDB/IMDb image hosts). Sent without our X-Api-Key, which must never leave
     * our server. Null on any failure: a missing picture is not worth an error message.
     */
    static byte[] fetchImage(String url, OkHttpClient http) {
        HttpUrl parsed = url == null ? null : HttpUrl.parse(url);
        if (parsed == null) {
            return null;
        }
        OkHttpClient client = http.newBuilder().callTimeout(20, TimeUnit.SECONDS).build();
        try (Response response = client.newCall(new Request.Builder().url(parsed).build()).execute()) {
            ResponseBody body = response.body();
            if (response.code() != 200 || body.contentLength() > MAX_SUBTITLE_BYTES) {
                return null;
            }
            byte[] bytes = body.bytes();
            return bytes.length == 0 || bytes.length > MAX_SUBTITLE_BYTES ? null : bytes;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static BgSubsInfo parseInfo(byte[] body) throws BgSubsException {
        try {
            return BgSubsInfo.parse(new String(body, "UTF-8"));
        } catch (JSONException | IOException e) {
            throw new BgSubsException(BgSubsException.Kind.SERVER, "invalid server response");
        }
    }

    /** Trades the server's login password for a token for this device (POST /login). */
    static String login(String server, String password, String device, OkHttpClient http) throws BgSubsException {
        String pw = password == null ? "" : password.trim();
        if (pw.isEmpty()) {
            throw new BgSubsException(BgSubsException.Kind.WRONG_PASSWORD, "empty password");
        }
        HttpUrl base = serverUrl(server);
        if (base == null) {
            throw new BgSubsException(BgSubsException.Kind.BAD_SERVER, "invalid server address");
        }
        String json;
        try {
            json = new JSONObject().put("password", pw).put("device", device == null ? "device" : device).toString();
        } catch (JSONException e) {
            throw new BgSubsException(BgSubsException.Kind.SERVER, "cannot build request");
        }
        Request request = new Request.Builder()
                .url(base.newBuilder().addPathSegment("login").build())
                .post(RequestBody.create(json, MediaType.get("application/json; charset=utf-8")))
                .build();
        OkHttpClient client = http.newBuilder().callTimeout(30, TimeUnit.SECONDS).build();
        try (Response response = client.newCall(request).execute()) {
            String body = response.body().string();
            switch (response.code()) {
                case 200:
                    try {
                        return new JSONObject(body).getString("token");
                    } catch (JSONException e) {
                        throw new BgSubsException(BgSubsException.Kind.SERVER, "invalid server response");
                    }
                case 401:
                    throw new BgSubsException(BgSubsException.Kind.WRONG_PASSWORD, detail(body, "wrong password"));
                case 429:
                    throw new BgSubsException(BgSubsException.Kind.RATE_LIMITED, detail(body, "too many attempts"));
                case 404:
                    throw new BgSubsException(BgSubsException.Kind.LOGIN_DISABLED, detail(body, "login not enabled"));
                default:
                    throw new BgSubsException(BgSubsException.Kind.SERVER, detail(body, "HTTP " + response.code()));
            }
        } catch (IOException e) {
            throw new BgSubsException(BgSubsException.Kind.NETWORK, e.getMessage() == null ? "network error" : e.getMessage());
        }
    }

    /** Aborts the request in progress, if any; the blocked call then fails with NETWORK. */
    void cancel() {
        Call call = currentCall;
        if (call != null) {
            call.cancel();
        }
    }

    /** The /search URL, or null when the server address is not a valid http(s) URL. */
    static HttpUrl searchUrl(String server, BgSubsQuery query) {
        HttpUrl base = serverUrl(server);
        if (base == null) {
            return null;
        }
        HttpUrl.Builder b = base.newBuilder().addPathSegment("search").addQueryParameter("q", query.title);
        if (query.year != null) b.addQueryParameter("year", String.valueOf(query.year));
        if (query.season != null) b.addQueryParameter("season", String.valueOf(query.season));
        if (query.episode != null) b.addQueryParameter("episode", String.valueOf(query.episode));
        return b.build();
    }

    static SearchResponse parseSearch(String json) throws JSONException {
        JSONObject root = new JSONObject(json);
        SearchResponse response = new SearchResponse();
        JSONArray results = root.optJSONArray("results");
        for (int i = 0; results != null && i < results.length(); i++) {
            JSONObject o = results.getJSONObject(i);
            Result r = new Result();
            r.id = o.getString("id");
            r.source = string(o, "source");
            r.title = string(o, "title");
            r.release = string(o, "release");
            r.fps = string(o, "fps");
            r.date = string(o, "date");
            r.year = integer(o, "year");
            r.downloads = integer(o, "downloads");
            r.filesHint = integer(o, "files_hint");
            r.machineTranslated = o.optBoolean("machine_translated", false);
            r.manual = o.optBoolean("manual", false);
            r.production = string(o, "production");
            response.results.add(r);
        }
        JSONArray errors = root.optJSONArray("errors");
        for (int i = 0; errors != null && i < errors.length(); i++) {
            JSONObject o = errors.getJSONObject(i);
            response.errors.add(string(o, "source") + " (" + string(o, "message") + ")");
        }
        return response;
    }

    static List<FileEntry> parseFiles(String json) throws JSONException {
        JSONArray files = new JSONObject(json).getJSONArray("files");
        List<FileEntry> entries = new ArrayList<>();
        for (int i = 0; i < files.length(); i++) {
            JSONObject o = files.getJSONObject(i);
            FileEntry e = new FileEntry();
            e.n = o.getInt("n");
            e.name = o.getString("name");
            entries.add(e);
        }
        return entries;
    }

    private SearchResponse parse(byte[] body) throws BgSubsException {
        try {
            return parseSearch(new String(body, "UTF-8"));
        } catch (JSONException | IOException e) {
            throw new BgSubsException(BgSubsException.Kind.SERVER, "invalid server response");
        }
    }

    private HttpUrl base() throws BgSubsException {
        checkConfigured();
        HttpUrl url = serverUrl(server);
        if (url == null) {
            throw new BgSubsException(BgSubsException.Kind.BAD_SERVER, "invalid server address");
        }
        return url;
    }

    private HttpUrl checkedSearchUrl(BgSubsQuery query) throws BgSubsException {
        HttpUrl url = searchUrl(server, query);
        if (url == null) {
            throw new BgSubsException(BgSubsException.Kind.BAD_SERVER, "invalid server address");
        }
        return url;
    }

    private void checkConfigured() throws BgSubsException {
        if (token.isEmpty() || server.isEmpty()) {
            throw new BgSubsException(BgSubsException.Kind.NO_TOKEN, "server or token not set");
        }
    }

    private byte[] get(HttpUrl url) throws BgSubsException {
        return send(url, null);
    }

    /** GET, or POST when there is a body; errors are mapped the same way for both. */
    private byte[] send(HttpUrl url, RequestBody post) throws BgSubsException {
        checkConfigured();
        Request.Builder builder = new Request.Builder().url(url).header("X-Api-Key", token);
        if (post != null) builder.post(post);
        Request request = builder.build();
        Call call = http.newCall(request);
        currentCall = call;
        try (Response response = call.execute()) {
            ResponseBody body = response.body();
            int code = response.code();
            if (code == 200) {
                if (body.contentLength() > MAX_SUBTITLE_BYTES) {
                    throw new BgSubsException(BgSubsException.Kind.SERVER, "response too large");
                }
                return body.bytes();
            }
            String detail = detail(body.string(), "HTTP " + code);
            if (code == 401) throw new BgSubsException(BgSubsException.Kind.UNAUTHORIZED, detail);
            if (code == 422) throw new BgSubsException(BgSubsException.Kind.UNPROCESSABLE, detail);
            if (code == 404) throw new BgSubsException(BgSubsException.Kind.NOT_FOUND, detail);
            if (code == 503) throw new BgSubsException(BgSubsException.Kind.UNAVAILABLE, detail);
            throw new BgSubsException(BgSubsException.Kind.SERVER, detail);
        } catch (IOException e) {
            throw new BgSubsException(BgSubsException.Kind.NETWORK, e.getMessage() == null ? "network error" : e.getMessage());
        } finally {
            currentCall = null;
        }
    }

    private static String detail(String body, String fallback) {
        try {
            Object detail = new JSONObject(body).opt("detail");
            return detail instanceof String ? (String) detail : fallback;
        } catch (JSONException e) {
            return fallback;
        }
    }

    private static String string(JSONObject o, String key) {
        return o.isNull(key) ? null : o.optString(key, null);
    }

    private static Integer integer(JSONObject o, String key) {
        return o.isNull(key) ? null : o.optInt(key);
    }

    /**
     * Parses the server address; null if it is not a usable http(s) URL. Parsed as a whole (not with "/search"
     * appended as text), because OkHttp reads "http:/search" leniently as host "search".
     */
    private static HttpUrl serverUrl(String server) {
        String s = normalizeServer(server);
        HttpUrl url = s.isEmpty() ? null : HttpUrl.parse(s);
        return url == null || url.host().isEmpty() ? null : url;
    }

    /** Trims, drops trailing slashes and assumes https:// when no scheme was typed ("subs.dushkov.eu"). */
    private static String normalizeServer(String server) {
        String s = server == null ? "" : server.trim();
        boolean hasScheme = s.contains("://");  // checked before stripping, or "http://" would become host "http"
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        if (!s.isEmpty() && !hasScheme) {
            s = "https://" + s;
        }
        return s;
    }

    /** Name shown to the viewer for a server-side source id. */
    static String sourceName(String source) {
        if (source == null) return "?";
        switch (source) {
            case "sabbz": return "sab.bz";
            case "unacs": return "subsunacs";
            case "subdl": return "SubDL";
            case "opensubtitles": return "OpenSubtitles";
            case "subsource": return "SubSource";
            case "subsland": return "SubsLand";
            default: return source;
        }
    }

    private static String groupThousands(int n) {
        DecimalFormatSymbols symbols = new DecimalFormatSymbols(Locale.ROOT);
        symbols.setGroupingSeparator('\u00A0');  // no-break space, as in Bulgarian "12 474"
        return new DecimalFormat("#,##0", symbols).format(n);
    }

    static final class Result {
        String id, source, title, release, fps, date;
        Integer year, downloads, filesHint;
        boolean manual;  // the server cannot download it: the viewer sends the file from a phone
        boolean machineTranslated;
        String production;

        /** First row: the release name (without site wording such as "За рилийза"), or the title. */
        String primaryLine() {
            String r = stripSitePrefix(release);
            if (!r.isEmpty()) return r;
            return title != null ? title : "?";
        }

        /** fps · downloads · files · date, skipping what the source does not give. */
        String detailLine() {
            List<String> parts = new ArrayList<>();
            if (machineTranslated) {
                parts.add("⚠ машинен превод");
            } else if ("improved".equals(production)) {
                parts.add("подобрени");
            } else if ("retail".equals(production)) {
                parts.add("официални");
            } else if ("verified".equals(production)) {
                parts.add("проверени");
            }
            if (fps != null) parts.add(fps + " fps");
            if (downloads != null) parts.add(groupThousands(downloads) + (downloads == 1 ? " изтегляне" : " изтегляния"));
            if (filesHint != null && filesHint > 1) parts.add(filesHint + " файла");
            if (date != null) parts.add(date);
            return String.join(" · ", parts);
        }

        /** Second row as one string: source · details. */
        String metaLine() {
            String details = detailLine();
            return details.isEmpty() ? sourceName(source) : sourceName(source) + " · " + details;
        }
    }

    // wording subsunacs puts before the release name in its notes
    private static final String[] SITE_PREFIXES = {
            "субтитри за версията", "субтитрите са за", "за рилийза", "за релийза", "рилийз", "релийз",
    };

    static String stripSitePrefix(String text) {
        if (text == null) return "";
        String t = text.trim();
        String lower = t.toLowerCase(Locale.ROOT);
        for (String prefix : SITE_PREFIXES) {
            if (lower.startsWith(prefix)) {
                t = t.substring(prefix.length()).replaceFirst("^[\\s:\\-]+", "");
                break;
            }
        }
        return t.trim();
    }

    static final class SearchResponse {
        final List<Result> results = new ArrayList<>();
        final List<String> errors = new ArrayList<>();
    }

    static final class Upload {
        String token, id, qr;
    }

    static final class FileEntry {
        int n;
        String name;
    }

    static final class BgSubsException extends Exception {
        enum Kind { NO_TOKEN, BAD_SERVER, UNAUTHORIZED, NETWORK, SERVER, UNPROCESSABLE,
            WRONG_PASSWORD, RATE_LIMITED, LOGIN_DISABLED, NOT_FOUND, UNAVAILABLE }

        final Kind kind;
        final boolean forViewer;  // the message is already Bulgarian text for the screen

        BgSubsException(Kind kind, String message) {
            this(kind, message, false);
        }

        BgSubsException(Kind kind, String message, boolean forViewer) {
            super(message);
            this.kind = kind;
            this.forViewer = forViewer;
        }
    }
}
