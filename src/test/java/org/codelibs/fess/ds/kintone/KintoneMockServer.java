/*
 * Copyright 2012-2025 CodeLibs Project and the Others.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
 * either express or implied. See the License for the specific language
 * governing permissions and limitations under the License.
 */
package org.codelibs.fess.ds.kintone;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.sun.net.httpserver.HttpServer;

/**
 * A local HTTP server standing in for the kintone REST API and the User API, answering with the shapes of
 * their documentation. A route is a path, plus the {@code id}, {@code app} or {@code code} parameter. User
 * API listings are sliced by {@code size} and {@code offset}, and record listings follow their query.
 */
public class KintoneMockServer {

    /** One canned response. */
    public record Response(int status, String body, Map<String, String> headers) {
    }

    /** One received request, with its decoded parameters. */
    public record Request(String path, Map<String, String> params, String authorization) {
    }

    private record Listing(String field, List<String> items) {
    }

    private static final Pattern RECORD_QUERY = Pattern.compile("\\$id > (\\d+) order by \\$id asc limit (\\d+)");

    private final Map<String, Deque<Response>> routes = new HashMap<>();

    private final Map<String, Listing> listings = new HashMap<>();

    private final Map<String, List<String>> records = new HashMap<>();

    private final List<Request> requests = new ArrayList<>();

    private HttpServer server;

    public void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            final String path = exchange.getRequestURI().getRawPath();
            final Map<String, String> params = new LinkedHashMap<>();
            final String query = exchange.getRequestURI().getRawQuery();
            if (query != null) {
                for (final String param : query.split("&")) {
                    final int pos = param.indexOf('=');
                    params.put(decode(param.substring(0, pos)), decode(param.substring(pos + 1)));
                }
            }
            final Response response;
            synchronized (this) {
                requests.add(new Request(path, params, exchange.getRequestHeaders().getFirst("X-Cybozu-Authorization")));
                response = respond(path, params);
            }
            response.headers().forEach((k, v) -> exchange.getResponseHeaders().add(k, v));
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            final byte[] bytes = response.body().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(response.status(), bytes.length == 0 ? -1 : bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
    }

    private Response respond(final String path, final Map<String, String> params) {
        final String key = key(path, params);
        final Deque<Response> queue = routes.get(key);
        if (queue != null) {
            return queue.size() > 1 ? queue.poll() : queue.peek();
        }
        final Listing listing = listings.get(key);
        if (listing != null) {
            final int size = Integer.parseInt(params.getOrDefault("size", "100"));
            final int offset = Integer.parseInt(params.getOrDefault("offset", "0"));
            return ok(object(listing.field(), listing.items().stream().skip(offset).limit(size).toList()));
        }
        if ("/k/v1/records.json".equals(path) && records.containsKey(params.get("app"))) {
            final Matcher matcher = RECORD_QUERY.matcher(params.getOrDefault("query", ""));
            if (matcher.matches()) {
                final long last = Long.parseLong(matcher.group(1));
                return ok(object("records",
                        records.get(params.get("app"))
                                .stream()
                                .filter(record -> idOf(record) > last)
                                .limit(Long.parseLong(matcher.group(2)))
                                .toList()));
            }
        }
        return new Response(404, "{\"code\":\"GAIA_AP01\",\"id\":\"x\",\"message\":\"not found\"}", Map.of());
    }

    private static long idOf(final String record) {
        final Matcher matcher = Pattern.compile("\"\\$id\":\\{\"type\":\"__ID__\",\"value\":\"(\\d+)\"").matcher(record);
        return matcher.find() ? Long.parseLong(matcher.group(1)) : -1;
    }

    private static String key(final String path, final Map<String, String> params) {
        for (final String name : new String[] { "id", "app", "code" }) {
            if (params.containsKey(name) && !"/k/v1/records.json".equals(path)) {
                return path + "?" + name + "=" + params.get(name);
            }
        }
        return path;
    }

    private static String decode(final String value) {
        return URLDecoder.decode(value, StandardCharsets.UTF_8);
    }

    public void stop() {
        server.stop(0);
    }

    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** Replaces the responses of a route; it answers them in order and repeats the last one. */
    public synchronized void on(final String route, final Response... responses) {
        listings.remove(route);
        routes.put(route, new ArrayDeque<>(Arrays.asList(responses)));
    }

    public void json(final String route, final String body) {
        on(route, ok(body));
    }

    public synchronized void listing(final String route, final String field, final String... items) {
        routes.remove(route);
        listings.put(route, new Listing(field, List.of(items)));
    }

    public synchronized void records(final int app, final String... items) {
        records.put(String.valueOf(app), List.of(items));
    }

    public static Response ok(final String body) {
        return new Response(200, body, Map.of());
    }

    public static Response error(final int status, final String code) {
        return new Response(status, "{\"code\":\"" + code + "\",\"id\":\"x\",\"message\":\"refused\"}", Map.of());
    }

    public static Response status(final int status, final Map<String, String> headers) {
        return new Response(status, "", headers);
    }

    public synchronized List<Request> requests() {
        return new ArrayList<>(requests);
    }

    public int count(final String path) {
        return (int) requests().stream().filter(r -> r.path().equals(path)).count();
    }

    // ===== JSON shaped like the APIs =====

    public static String object(final String field, final List<String> items) {
        return "{\"" + field + "\":[" + String.join(",", items) + "]}";
    }

    public static String array(final String field, final String... items) {
        return object(field, List.of(items));
    }

    public static String quote(final String value) {
        return value == null ? "null" : "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
    }

    public static String user(final String code, final String email, final boolean valid) {
        return "{\"id\":\"" + Math.abs(code.hashCode()) + "\",\"code\":" + quote(code) + ",\"valid\":" + valid + ",\"name\":" + quote(code)
                + ",\"email\":" + quote(email) + "}";
    }

    public static String service(final String code, final String... services) {
        return "{\"code\":" + quote(code) + ",\"services\":["
                + Arrays.stream(services).map(KintoneMockServer::quote).collect(Collectors.joining(",")) + "]}";
    }

    /** An entry of {@code organization/users.json}. */
    public static String userTitle(final String code) {
        return "{\"user\":{\"code\":" + quote(code) + "},\"title\":null}";
    }

    public static String organization(final String code, final String parentCode) {
        return "{\"code\":" + quote(code) + ",\"parentCode\":" + quote(parentCode) + "}";
    }

    public static String app(final int id, final String name, final String spaceId, final String creator) {
        return "{\"appId\":\"" + id + "\",\"name\":" + quote(name) + ",\"spaceId\":" + quote(spaceId) + ",\"creator\":{\"code\":"
                + quote(creator) + ",\"name\":" + quote(creator) + "}}";
    }

    public static String acl(final String... rows) {
        return "{\"rights\":[" + String.join(",", rows) + "],\"revision\":\"2\"}";
    }

    public static String row(final String type, final String code, final boolean includeSubs, final boolean viewable) {
        return "{\"entity\":{\"type\":\"" + type + "\",\"code\":" + quote(code) + "},\"includeSubs\":" + includeSubs
                + ",\"appEditable\":false,\"recordViewable\":" + viewable + "}";
    }

    public static String everyone(final boolean viewable) {
        return row("GROUP", "everyone", false, viewable);
    }

    public static String space(final boolean isPrivate, final boolean isGuest) {
        return "{\"id\":\"1\",\"isPrivate\":" + isPrivate + ",\"isGuest\":" + isGuest + "}";
    }

    public static String member(final String type, final String code, final boolean includeSubs) {
        return "{\"entity\":{\"type\":\"" + type + "\",\"code\":" + quote(code) + "},\"isAdmin\":false"
                + ("ORGANIZATION".equals(type) ? ",\"includeSubs\":" + includeSubs : "") + "}";
    }

    public static String fieldAcl(final String... codes) {
        return "{\"rights\":[" + Arrays.stream(codes)
                .map(code -> "{\"code\":" + quote(code) + ",\"entities\":[{\"accessibility\":\"NONE\",\"entity\":{\"type\":\"GROUP\","
                        + "\"code\":\"everyone\"},\"includeSubs\":false}]}")
                .collect(Collectors.joining(",")) + "],\"revision\":\"2\"}";
    }

    public static String settings(final String titleField) {
        return "{\"name\":\"app\",\"titleField\":{\"selectionMode\":\"MANUAL\",\"code\":" + quote(titleField) + "}}";
    }

    public static String field(final String code, final String type, final String value) {
        return quote(code) + ":{\"type\":\"" + type + "\",\"value\":" + value + "}";
    }

    public static String text(final String code, final String value) {
        return field(code, "SINGLE_LINE_TEXT", quote(value));
    }

    public static String record(final long id, final String... fields) {
        final List<String> all = new ArrayList<>();
        all.add("\"$id\":{\"type\":\"__ID__\",\"value\":\"" + id + "\"}");
        all.add("\"$revision\":{\"type\":\"__REVISION__\",\"value\":\"7\"}");
        all.addAll(Arrays.asList(fields));
        return "{" + String.join(",", all) + "}";
    }
}
