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

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codelibs.core.lang.StringUtil;
import org.codelibs.fess.Constants;
import org.codelibs.fess.app.service.FailureUrlService;
import org.codelibs.fess.crawler.exception.CrawlingAccessException;
import org.codelibs.fess.ds.AbstractDataStore;
import org.codelibs.fess.ds.callback.IndexUpdateCallback;
import org.codelibs.fess.entity.DataStoreParams;
import org.codelibs.fess.exception.DataStoreCrawlingException;
import org.codelibs.fess.exception.DataStoreException;
import org.codelibs.fess.helper.CrawlerStatsHelper;
import org.codelibs.fess.helper.CrawlerStatsHelper.StatsAction;
import org.codelibs.fess.helper.CrawlerStatsHelper.StatsKeyObject;
import org.codelibs.fess.helper.PermissionHelper;
import org.codelibs.fess.opensearch.config.exentity.DataConfig;
import org.codelibs.fess.util.ComponentUtil;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Indexes the records of kintone apps. The users who may view them are offered to the crawl script as
 * {@code kintone.roles}.
 *
 * <p>
 * Every run is a full crawl. When anything cannot be read, {@code storeData} throws, so Fess keeps the
 * documents of the previous crawls instead of removing what was not read.
 * </p>
 */
public class KintoneDataStore extends AbstractDataStore {

    private static final Logger logger = LogManager.getLogger(KintoneDataStore.class);

    /** Comma-separated app IDs. */
    protected static final String APPS_PARAM = "apps";
    /** What a user of Fess is called: {@code code} or {@code email}. */
    protected static final String USER_NAME_PARAM = "user_name";
    /** Permissions added to the roles of every document. */
    protected static final String DEFAULT_PERMISSIONS_PARAM = "default_permissions";

    private static final String KEEP_EXPIRES_DOCS_PARAM = "keep_expires_docs";

    /** The script value which holds the roles; permissions are read only when a script refers to it. */
    private static final String ROLES_VALUE = "kintone.roles";

    private static final int RECORD_LIMIT = 500;

    /**
     * Default constructor.
     */
    public KintoneDataStore() {
        super();
    }

    @Override
    protected String getName() {
        return this.getClass().getSimpleName();
    }

    @Override
    public void store(final DataConfig config, final IndexUpdateCallback callback, final DataStoreParams initParamMap) {
        // The roles are part of the document ID, so a revoked user would keep the old documents until they expire.
        if (usesRoles(config.getHandlerScriptMap()) && !config.getHandlerParameterMap().containsKey(KEEP_EXPIRES_DOCS_PARAM)) {
            initParamMap.put(KEEP_EXPIRES_DOCS_PARAM, Constants.FALSE);
        }
        super.store(config, callback, initParamMap);
    }

    /** The settings of one crawl. */
    private record Settings(List<String> apps, boolean useRoles, KintoneReaders.UserName userName, List<String> defaultRoles) {
    }

    /** What storing a document needs. */
    private record Crawl(DataConfig dataConfig, IndexUpdateCallback callback, DataStoreParams paramMap, Map<String, String> scriptMap,
            Map<String, Object> defaultDataMap, KintoneClient client, Settings settings, KintoneReaders readers, List<String> unindexed) {
    }

    /** An app being crawled. */
    private record App(String id, String name, String titleField, Set<String> excludedFields, List<String> roles) {
    }

    @Override
    protected void storeData(final DataConfig dataConfig, final IndexUpdateCallback callback, final DataStoreParams paramMap,
            final Map<String, String> scriptMap, final Map<String, Object> defaultDataMap) {
        final Settings settings = readSettings(paramMap, usesRoles(scriptMap));
        if (settings.useRoles()) {
            warnIfGuestRoles(settings, defaultDataMap);
        }
        final KintoneClient client = createClient(paramMap);
        client.setAlive(() -> alive);
        final Crawl crawl = new Crawl(dataConfig, callback, paramMap, scriptMap, defaultDataMap, client, settings,
                settings.useRoles() ? new KintoneReaders(client, settings.userName()) : null, new ArrayList<>());

        final List<String> failed = new ArrayList<>();
        for (final String appId : settings.apps()) {
            checkAlive();
            try {
                crawlApp(crawl, appId);
            } catch (final DataStoreException e) {
                checkAlive();
                logger.warn("Failed to crawl the kintone app {}.", appId, e);
                ComponentUtil.getComponent(FailureUrlService.class)
                        .store(dataConfig, e.getClass().getCanonicalName(), client.getUrl() + "/k/" + appId + "/", e);
                failed.add(appId + " (" + e.getMessage() + ")");
            }
        }
        if (!failed.isEmpty()) {
            // returning normally would let Fess remove the documents which were not read
            throw new DataStoreException("Failed to crawl the kintone app " + String.join(", ", failed));
        }
        if (!crawl.unindexed().isEmpty()) {
            // and their previous copies with them
            throw new DataStoreException(
                    crawl.unindexed().size() + " documents could not be indexed, for example " + crawl.unindexed().get(0));
        }
    }

    /**
     * Creates the kintone client.
     *
     * @param paramMap the parameters
     * @return the client
     */
    protected KintoneClient createClient(final DataStoreParams paramMap) {
        return new KintoneClient(paramMap);
    }

    private static boolean usesRoles(final Map<String, String> scriptMap) {
        return scriptMap.values().stream().anyMatch(value -> value != null && value.contains(ROLES_VALUE));
    }

    private static void warnIfGuestRoles(final Settings settings, final Map<String, Object> defaultDataMap) {
        final Set<String> guestRoles = new LinkedHashSet<>(settings.defaultRoles());
        guestRoles.addAll(getConfigRoles(defaultDataMap));
        guestRoles.retainAll(ComponentUtil.getFessConfig().getSearchGuestRoleList());
        if (!guestRoles.isEmpty()) {
            logger.warn("{} holds the guest role(s) {}, so anonymous searches find every document. Remove "
                    + "{role}guest from the Permissions of the crawl config (and from {}) to restrict the documents to those who may "
                    + "view them in kintone.", ROLES_VALUE, guestRoles, DEFAULT_PERMISSIONS_PARAM);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<String> getConfigRoles(final Map<String, Object> defaultDataMap) {
        return defaultDataMap.get(ComponentUtil.getFessConfig().getIndexFieldRole()) instanceof final List<?> roles ? (List<String>) roles
                : List.of();
    }

    private void checkAlive() {
        if (!alive) {
            throw new DataStoreException("The kintone crawl was stopped.");
        }
    }

    private void crawlApp(final Crawl crawl, final String appId) {
        final KintoneClient client = crawl.client();
        final JsonNode app = client.get("/k/v1/app.json?id=" + appId);
        final String name = app.path("name").asText("");
        if (name.isEmpty()) {
            throw new DataStoreException("kintone did not return the app.");
        }
        List<String> roles = List.of();
        Set<String> excludedFields = Set.of();
        // first, so that no document is stored when the readers are unknown
        if (crawl.settings().useRoles()) {
            if (!client.getArray("/k/v1/record/acl.json?app=" + appId, "rights").isEmpty()) {
                logger.warn("The kintone app {} is skipped because it has record permissions, which are not supported.", appId);
                return;
            }
            final Set<String> allRoles = new LinkedHashSet<>(crawl.readers().of(appId, app));
            allRoles.addAll(crawl.settings().defaultRoles());
            allRoles.addAll(getConfigRoles(crawl.defaultDataMap()));
            if (allRoles.isEmpty()) {
                logger.info("Nobody may view the records of the kintone app {}; none is indexed.", appId);
                return;
            }
            roles = List.copyOf(allRoles);
            excludedFields = readRestrictedFields(client, appId);
        }
        final String titleField =
                client.get("/k/v1/app/settings.json?app=" + appId).path("titleField").path("code").asText(StringUtil.EMPTY);
        logger.info("Crawling the kintone app {}.", appId);
        crawlRecords(crawl, new App(appId, name, titleField, excludedFields, roles));
    }

    /**
     * Returns the fields which some users may not view. A group field is not part of a record, so the
     * fields inside a restricted group are taken from the form layout.
     */
    private static Set<String> readRestrictedFields(final KintoneClient client, final String appId) {
        final Set<String> fields = new HashSet<>();
        client.getArray("/k/v1/field/acl.json?app=" + appId, "rights").forEach(right -> {
            final String code = right.path("code").asText("");
            if (code.isEmpty()) {
                throw new DataStoreException("kintone did not return the code of a field with permissions.");
            }
            fields.add(code);
        });
        if (!fields.isEmpty()) {
            for (final JsonNode row : client.getArray("/k/v1/app/form/layout.json?app=" + appId, "layout")) {
                if ("GROUP".equals(row.path("type").asText()) && fields.contains(row.path("code").asText())) {
                    row.findValuesAsText("code").forEach(fields::add);
                }
            }
        }
        return fields;
    }

    private void crawlRecords(final Crawl crawl, final App app) {
        long last = 0;
        while (true) {
            checkAlive();
            // paging by record ID: there is no limit like that of offset, and no cursor to expire
            final String query = "$id > " + last + " order by $id asc limit " + RECORD_LIMIT;
            final JsonNode records =
                    crawl.client().getArray("/k/v1/records.json?app=" + app.id() + "&query=" + KintoneClient.encode(query), "records");
            if (records.isEmpty()) {
                return;
            }
            for (final JsonNode record : records) {
                checkAlive();
                final long id = record.path("$id").path("value").asLong();
                if (id <= last) {
                    throw new DataStoreException("kintone did not return the records in the order of their IDs.");
                }
                last = id;
                store(crawl, newFields(crawl.client(), app, id, record), app.roles());
            }
        }
    }

    private static Map<String, Object> newFields(final KintoneClient client, final App app, final long id, final JsonNode record) {
        final Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("app_id", app.id());
        fields.put("app_name", app.name());
        fields.put("record_id", Long.toString(id));
        fields.put("url", client.getUrl() + "/k/" + app.id() + "/show#record=" + id);
        fields.put("title", title(app, id, record));
        fields.put("content", KintoneRecordText.content(record, app.excludedFields()));
        record.properties().forEach(entry -> {
            if (app.excludedFields().contains(entry.getKey())) {
                return;
            }
            final JsonNode field = entry.getValue();
            switch (field.path("type").asText()) {
            case "CREATOR" -> fields.put("creator", KintoneRecordText.value(field));
            case "MODIFIER" -> fields.put("modifier", KintoneRecordText.value(field));
            case "CREATED_TIME" -> fields.put("created", toDate(field.path("value").asText(null)));
            case "UPDATED_TIME" -> fields.put("updated", toDate(field.path("value").asText(null)));
            default -> {
                // only in the content
            }
            }
        });
        return fields;
    }

    /** The title field of the app, unless it is left out or is only the record number. */
    private static String title(final App app, final long id, final JsonNode record) {
        final JsonNode field = record.path(app.titleField());
        if (!app.excludedFields().contains(app.titleField()) && !"RECORD_NUMBER".equals(field.path("type").asText())) {
            final String title = KintoneRecordText.value(field).replaceAll("\\s+", " ").strip();
            if (!title.isEmpty()) {
                return title;
            }
        }
        return app.name() + " #" + id;
    }

    private void store(final Crawl crawl, final Map<String, Object> fields, final List<String> roles) {
        final CrawlerStatsHelper crawlerStatsHelper = ComponentUtil.getCrawlerStatsHelper();
        final String url = (String) fields.get("url");
        final StatsKeyObject statsKey = new StatsKeyObject(url);
        final Map<String, Object> dataMap = new HashMap<>(crawl.defaultDataMap());
        try {
            crawlerStatsHelper.begin(statsKey);
            if (crawl.settings().useRoles()) {
                fields.put("roles", new ArrayList<>(roles));
            }
            final Map<String, Object> resultMap = new LinkedHashMap<>(crawl.paramMap().asMap());
            resultMap.computeIfPresent(KintoneClient.PASSWORD_PARAM, (k, v) -> null);
            resultMap.put("kintone", fields);
            crawlerStatsHelper.record(statsKey, StatsAction.PREPARED);

            final String scriptType = getScriptType(crawl.paramMap());
            for (final Map.Entry<String, String> entry : crawl.scriptMap().entrySet()) {
                final Object value = convertValue(scriptType, entry.getValue(), resultMap);
                if (value != null) {
                    dataMap.put(entry.getKey(), value);
                }
            }
            crawlerStatsHelper.record(statsKey, StatsAction.EVALUATED);
            crawl.callback().store(crawl.paramMap(), dataMap);
            crawlerStatsHelper.record(statsKey, StatsAction.FINISHED);
        } catch (final CrawlingAccessException e) {
            crawl.unindexed().add(url);
            logger.warn("Failed to index {}.", url, e);
            final Throwable cause = e instanceof DataStoreCrawlingException && e.getCause() != null ? e.getCause() : e;
            ComponentUtil.getComponent(FailureUrlService.class).store(crawl.dataConfig(), cause.getClass().getCanonicalName(), url, cause);
            crawlerStatsHelper.record(statsKey, StatsAction.ACCESS_EXCEPTION);
        } catch (final DataStoreException e) {
            throw e;
        } catch (final Exception e) {
            crawl.unindexed().add(url);
            logger.warn("Failed to index {}.", url, e);
            ComponentUtil.getComponent(FailureUrlService.class).store(crawl.dataConfig(), e.getClass().getCanonicalName(), url, e);
            crawlerStatsHelper.record(statsKey, StatsAction.EXCEPTION);
        } finally {
            crawlerStatsHelper.done(statsKey);
        }
        final long readInterval = getReadInterval(crawl.paramMap());
        if (readInterval > 0) {
            sleep(readInterval);
        }
    }

    private Settings readSettings(final DataStoreParams paramMap, final boolean useRoles) {
        final List<String> apps = split(paramMap.getAsString(APPS_PARAM));
        if (apps.isEmpty() || !apps.stream().allMatch(app -> app.matches("\\d{1,18}"))) {
            throw new DataStoreException(APPS_PARAM + " is required: comma-separated app IDs.");
        }
        KintoneReaders.UserName userName = null;
        if (useRoles) {
            final String value = paramMap.getAsString(USER_NAME_PARAM, StringUtil.EMPTY).trim();
            userName = Arrays.stream(KintoneReaders.UserName.values())
                    .filter(v -> v.name().equalsIgnoreCase(value))
                    .findFirst()
                    .orElseThrow(() -> new DataStoreException(USER_NAME_PARAM + " is required when a script uses " + ROLES_VALUE
                            + ": code or email, whichever names your Fess users."));
        }
        return new Settings(apps, useRoles, userName, toRoles(paramMap, DEFAULT_PERMISSIONS_PARAM));
    }

    private static List<String> toRoles(final DataStoreParams paramMap, final String name) {
        final PermissionHelper permissionHelper = ComponentUtil.getPermissionHelper();
        return split(paramMap.getAsString(name)).stream().map(permission -> {
            final String role = permissionHelper.encode(permission);
            if (StringUtil.isBlank(role)) {
                throw new DataStoreException(name + " has an entry which is not a permission: " + permission);
            }
            return role;
        }).toList();
    }

    private static List<String> split(final String value) {
        if (StringUtil.isBlank(value)) {
            return List.of();
        }
        return Arrays.stream(value.split(",")).map(String::trim).filter(StringUtil::isNotBlank).distinct().toList();
    }

    private static Date toDate(final String value) {
        if (value == null) {
            return null;
        }
        try {
            return Date.from(Instant.parse(value));
        } catch (final DateTimeParseException e) {
            logger.debug("Not a timestamp: {}", value, e);
            return null;
        }
    }
}
