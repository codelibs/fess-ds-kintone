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
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import org.codelibs.core.lang.StringUtil;
import org.codelibs.curl.Curl;
import org.codelibs.curl.CurlException;
import org.codelibs.curl.CurlRequest;
import org.codelibs.curl.CurlResponse;
import org.codelibs.fess.entity.DataStoreParams;
import org.codelibs.fess.exception.DataStoreException;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * A client of the kintone REST API and the cybozu.com User API: password authentication, paging and
 * retries. Every failure is a {@link DataStoreException}.
 */
public class KintoneClient {

    /** The URL of the kintone domain. */
    protected static final String URL_PARAM = "url";
    /** The login name of the user who crawls. */
    protected static final String LOGIN_NAME_PARAM = "login_name";
    /** The password of the user who crawls. */
    protected static final String PASSWORD_PARAM = "password";
    /** How often a failed request is repeated. */
    protected static final String MAX_RETRY_COUNT_PARAM = "max_retry_count";
    /** The connection timeout in milliseconds. */
    protected static final String CONNECTION_TIMEOUT_PARAM = "connection_timeout";
    /** The read timeout in milliseconds. */
    protected static final String READ_TIMEOUT_PARAM = "read_timeout";

    private static final int PAGE_SIZE = 100;

    private static final long MAX_RETRY_WAIT_MILLIS = 600_000L;

    private static final ObjectMapper objectMapper = new ObjectMapper();

    private final String url;
    private final String authorization;
    private final int maxRetryCount;
    private final int connectionTimeout;
    private final int readTimeout;

    private BooleanSupplier alive = () -> true;

    /**
     * Creates a client from the data store parameters. No request is sent.
     *
     * @param paramMap the parameters
     */
    public KintoneClient(final DataStoreParams paramMap) {
        url = paramMap.getAsString(URL_PARAM, StringUtil.EMPTY).trim().replaceAll("/+$", "");
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            throw new DataStoreException(URL_PARAM + " must be the http or https URL of kintone.");
        }
        final String loginName = paramMap.getAsString(LOGIN_NAME_PARAM, StringUtil.EMPTY).trim();
        final String password = paramMap.getAsString(PASSWORD_PARAM, StringUtil.EMPTY);
        if (loginName.isEmpty()) {
            throw new DataStoreException(LOGIN_NAME_PARAM + " is required.");
        }
        if (password.isEmpty()) {
            throw new DataStoreException(PASSWORD_PARAM + " is required.");
        }
        authorization = Base64.getEncoder().encodeToString((loginName + ":" + password).getBytes(StandardCharsets.UTF_8));
        maxRetryCount = getNumber(paramMap, MAX_RETRY_COUNT_PARAM, 3);
        connectionTimeout = getNumber(paramMap, CONNECTION_TIMEOUT_PARAM, 10000);
        readTimeout = getNumber(paramMap, READ_TIMEOUT_PARAM, 30000);
    }

    /**
     * Sets the check which ends a wait when the crawl is stopped.
     *
     * @param alive returns {@code false} once the crawl is stopped
     */
    public void setAlive(final BooleanSupplier alive) {
        this.alive = alive;
    }

    /**
     * Returns the URL of the kintone domain.
     *
     * @return the URL without a trailing slash
     */
    public String getUrl() {
        return url;
    }

    /**
     * Encodes the value of a query parameter.
     *
     * @param value the value
     * @return the encoded value
     */
    public static String encode(final String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /**
     * Reads every item of a User API listing. The listings report no total, so they are read until a page
     * is empty.
     *
     * @param path the path below the URL, with its query
     * @param field the field holding the items
     * @param consumer receives each item
     */
    public void forEach(final String path, final String field, final Consumer<JsonNode> consumer) {
        final String base = path + (path.indexOf('?') < 0 ? "?" : "&") + "size=" + PAGE_SIZE + "&offset=";
        int offset = 0;
        while (true) {
            if (!alive.getAsBoolean()) {
                throw new DataStoreException("The crawl was stopped.");
            }
            final JsonNode items = getArray(base + offset, field);
            if (items.isEmpty()) {
                return;
            }
            items.forEach(consumer);
            offset += items.size();
        }
    }

    /**
     * Gets an array of a resource.
     *
     * @param path the path below the URL, with its query
     * @param field the field holding the array
     * @return the array
     */
    public JsonNode getArray(final String path, final String field) {
        final JsonNode value = get(path).path(field);
        // without it, a part of an answer could pass for the whole
        if (!value.isArray()) {
            throw new DataStoreException("kintone did not return " + field + " for " + toName(path) + ".");
        }
        return value;
    }

    /**
     * Gets one resource.
     *
     * @param path the path below the URL, with its query
     * @return the response
     */
    public JsonNode get(final String path) {
        int retries = 0;
        while (true) {
            final CurlRequest request = Curl.get(url + path)
                    .header("X-Cybozu-Authorization", authorization)
                    .header("Accept", "application/json")
                    .header("User-Agent", "fess-ds-kintone")
                    .timeout(connectionTimeout, readTimeout);
            // a redirect would carry the password to wherever it points
            request.onConnect((req, con) -> con.setInstanceFollowRedirects(false));
            int status = 0;
            long retryAfter = 0;
            Throwable cause = null;
            try (CurlResponse response = request.execute()) {
                status = response.getHttpStatusCode();
                if (status >= 200 && status < 300) {
                    try (InputStream in = response.getContentAsStream()) {
                        return objectMapper.readTree(in);
                    }
                }
                if (status != 429 && status < 500) {
                    throw new DataStoreException("kintone returned HTTP " + status + errorCode(response) + " for " + toName(path) + ".");
                }
                final String value = response.getHeaderValue("retry-after");
                if (value != null && value.matches("\\d{1,9}")) {
                    retryAfter = Math.min(Long.parseLong(value) * 1000L, MAX_RETRY_WAIT_MILLIS);
                }
            } catch (final CurlException | IOException e) {
                cause = e;
            }
            if (retries >= maxRetryCount) {
                throw new DataStoreException("Failed to access " + toName(path)
                        + (cause == null ? ": HTTP " + status : " (" + cause.getClass().getSimpleName() + ")") + ".", cause);
            }
            sleep(retryAfter > 0 ? retryAfter : 1000L << Math.min(retries, 6));
            if (!alive.getAsBoolean()) {
                throw new DataStoreException("The crawl was stopped.");
            }
            retries++;
        }
    }

    /**
     * Sleeps, waking early when the crawl is stopped.
     *
     * @param millis how long to sleep
     */
    protected void sleep(final long millis) {
        final long end = System.currentTimeMillis() + millis;
        long remaining = millis;
        while (remaining > 0 && alive.getAsBoolean()) {
            try {
                Thread.sleep(Math.min(remaining, 1000L));
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new DataStoreException("Interrupted while waiting for kintone.", e);
            }
            remaining = end - System.currentTimeMillis();
        }
    }

    /** The error code of kintone, for the log. */
    private static String errorCode(final CurlResponse response) {
        try (InputStream in = response.getContentAsStream()) {
            final String code = objectMapper.readTree(in).path("code").asText("");
            return code.matches("\\w+") ? " (" + code + ")" : StringUtil.EMPTY;
        } catch (final CurlException | IOException e) {
            return StringUtil.EMPTY;
        }
    }

    private static String toName(final String path) {
        final int query = path.indexOf('?');
        return query < 0 ? path : path.substring(0, query);
    }

    private static int getNumber(final DataStoreParams paramMap, final String name, final int defaultValue) {
        final String value = paramMap.getAsString(name, StringUtil.EMPTY).trim();
        if (value.isEmpty()) {
            return defaultValue;
        }
        if (!value.matches("\\d{1,9}")) {
            throw new DataStoreException(name + " is not a number: " + value);
        }
        return Integer.parseInt(value);
    }
}
