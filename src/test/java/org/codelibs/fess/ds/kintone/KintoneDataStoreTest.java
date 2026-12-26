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

import static org.codelibs.fess.ds.kintone.KintoneMockServer.acl;
import static org.codelibs.fess.ds.kintone.KintoneMockServer.app;
import static org.codelibs.fess.ds.kintone.KintoneMockServer.array;
import static org.codelibs.fess.ds.kintone.KintoneMockServer.error;
import static org.codelibs.fess.ds.kintone.KintoneMockServer.everyone;
import static org.codelibs.fess.ds.kintone.KintoneMockServer.field;
import static org.codelibs.fess.ds.kintone.KintoneMockServer.fieldAcl;
import static org.codelibs.fess.ds.kintone.KintoneMockServer.member;
import static org.codelibs.fess.ds.kintone.KintoneMockServer.ok;
import static org.codelibs.fess.ds.kintone.KintoneMockServer.organization;
import static org.codelibs.fess.ds.kintone.KintoneMockServer.record;
import static org.codelibs.fess.ds.kintone.KintoneMockServer.row;
import static org.codelibs.fess.ds.kintone.KintoneMockServer.service;
import static org.codelibs.fess.ds.kintone.KintoneMockServer.settings;
import static org.codelibs.fess.ds.kintone.KintoneMockServer.space;
import static org.codelibs.fess.ds.kintone.KintoneMockServer.status;
import static org.codelibs.fess.ds.kintone.KintoneMockServer.text;
import static org.codelibs.fess.ds.kintone.KintoneMockServer.user;
import static org.codelibs.fess.ds.kintone.KintoneMockServer.userTitle;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import org.codelibs.fess.app.service.FailureUrlService;
import org.codelibs.fess.crawler.exception.CrawlingAccessException;
import org.codelibs.fess.ds.callback.IndexUpdateCallback;
import org.codelibs.fess.entity.DataStoreParams;
import org.codelibs.fess.exception.DataStoreException;
import org.codelibs.fess.helper.CrawlerStatsHelper;
import org.codelibs.fess.helper.CrawlingInfoHelper;
import org.codelibs.fess.helper.PermissionHelper;
import org.codelibs.fess.helper.SystemHelper;
import org.codelibs.fess.opensearch.config.exentity.CrawlingConfig;
import org.codelibs.fess.opensearch.config.exentity.DataConfig;
import org.codelibs.fess.opensearch.config.exentity.FailureUrl;
import org.codelibs.fess.script.ScriptEngineFactory;
import org.codelibs.fess.util.ComponentUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

public class KintoneDataStoreTest extends UnitDsTestCase {

    private static final String ROLE = "role";

    private static final String APP_1 = "/k/1/show#record=1";

    private KintoneMockServer server;

    private KintoneDataStore dataStore;

    private final List<String> failures = new ArrayList<>();

    private final List<Long> sleeps = new ArrayList<>();

    private final TestIndexUpdateCallback callback = new TestIndexUpdateCallback();

    @Override
    public void setUp(final TestInfo testInfo) throws Exception {
        super.setUp(testInfo);
        server = new KintoneMockServer();
        server.start();

        final SystemHelper helper = new SystemHelper();
        ComponentUtil.register(helper, "systemHelper");
        ComponentUtil.register(new PermissionHelper() {
            {
                this.systemHelper = helper;
            }
        }, "permissionHelper");
        final CrawlerStatsHelper crawlerStatsHelper = new CrawlerStatsHelper();
        crawlerStatsHelper.init();
        ComponentUtil.register(crawlerStatsHelper, "crawlerStatsHelper");
        ComponentUtil.register(new CrawlingInfoHelper() {
            @Override
            public Date getDocumentExpires(final CrawlingConfig config) {
                return null;
            }
        }, "crawlingInfoHelper");
        ComponentUtil.register(new FailureUrlService() {
            @Override
            public FailureUrl store(final CrawlingConfig crawlingConfig, final String errorName, final String url, final Throwable e) {
                failures.add(url);
                return null;
            }
        }, FailureUrlService.class.getCanonicalName());
        final ScriptEngineFactory scriptEngineFactory = new ScriptEngineFactory();
        scriptEngineFactory.add("groovy", (template, resultMap) -> {
            if ("boom".equals(template)) {
                throw new IllegalStateException("the script failed");
            }
            Object value = resultMap;
            for (final String part : template.split("\\.")) {
                if (!(value instanceof Map)) {
                    return null;
                }
                value = ((Map<?, ?>) value).get(part);
            }
            return value;
        });
        ComponentUtil.register(scriptEngineFactory, "scriptEngineFactory");

        dataStore = new KintoneDataStore() {
            @Override
            protected KintoneClient createClient(final DataStoreParams paramMap) {
                return new KintoneClient(paramMap) {
                    @Override
                    protected void sleep(final long millis) {
                        sleeps.add(millis);
                    }
                };
            }
        };
        defaultRoutes();
    }

    @Override
    protected void tearDown(final TestInfo testInfo) throws Exception {
        try {
            server.stop();
        } finally {
            super.tearDown(testInfo);
        }
    }

    // ===== helpers =====

    private DataStoreParams params(final String... keyValues) {
        final DataStoreParams paramMap = new DataStoreParams();
        paramMap.put("url", server.url());
        paramMap.put("login_name", "crawler");
        paramMap.put("password", "p@ss:word");
        paramMap.put("apps", "1");
        paramMap.put("user_name", "code");
        for (int i = 0; i < keyValues.length; i += 2) {
            paramMap.put(keyValues[i], keyValues[i + 1]);
        }
        return paramMap;
    }

    private void crawl(final DataStoreParams paramMap) {
        crawl(paramMap, "kintone.roles", "Rconfig");
    }

    /** Crawls with a {@code role} script, or without one when it is null, and with a Permissions field. */
    private void crawl(final DataStoreParams paramMap, final String roleScript, final String... permissions) {
        final Map<String, String> scriptMap = new LinkedHashMap<>();
        if (roleScript != null) {
            scriptMap.put(ROLE, roleScript);
        }
        for (final String name : new String[] { "url", "title", "content", "app_id", "app_name", "record_id", "creator", "modifier",
                "created", "updated" }) {
            scriptMap.put(name, "kintone." + name);
        }
        scriptMap.put("secret", "password");
        final Map<String, Object> defaultDataMap = new HashMap<>();
        defaultDataMap.put(ROLE, List.of(permissions));
        dataStore.storeData(new DataConfig(), callback, paramMap, scriptMap, defaultDataMap);
    }

    private String fails(final DataStoreParams paramMap) {
        return assertThrows(DataStoreException.class, () -> crawl(paramMap)).getMessage();
    }

    private Map<String, Object> doc(final String urlSuffix) {
        return callback.getDataMaps()
                .stream()
                .filter(m -> m.get("url").toString().endsWith(urlSuffix))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no document " + urlSuffix + " in " + callback.getDataMaps()));
    }

    @SuppressWarnings("unchecked")
    private List<String> roles(final String urlSuffix) {
        return ((List<String>) doc(urlSuffix).get(ROLE)).stream().sorted().toList();
    }

    /** The readers of the one record of app 1 under these app permissions. */
    private List<String> readers(final String... rows) {
        server.json("/k/v1/app/acl.json?app=1", acl(rows));
        crawl(params());
        return roles(APP_1).stream().filter(role -> !"Rconfig".equals(role)).toList();
    }

    private void defaultRoutes() {
        server.listing("/v1/users.json", "users", user("alice", "Alice@Example.com", true), user("Bob", "bob@example.com", true),
                user("carol", "carol@example.com", true), user("dave", "dave@example.com", true), user("eve", "eve@example.com", true),
                user("frank", "frank@example.com", false), user("gina", "gina@example.com", true),
                user("Administrator", "admin@example.com", true));
        server.listing("/v1/users/services.json", "users", service("alice", "kintone"), service("Bob", "kintone", "garoon"),
                service("carol", "kintone"), service("dave", "kintone"), service("eve", "kintone"), service("frank", "kintone"),
                service("gina", "garoon"));
        server.listing("/v1/group/users.json?code=team", "users", user("alice", "", true), user("Bob", "", true));
        server.listing("/v1/organizations.json", "organizations", organization("hq", null), organization("sales", "hq"),
                organization("east", "sales"), organization("other", null));
        server.listing("/v1/organization/users.json?code=hq", "userTitles", userTitle("carol"));
        server.listing("/v1/organization/users.json?code=sales", "userTitles", userTitle("dave"));
        server.listing("/v1/organization/users.json?code=east", "userTitles", userTitle("eve"));
        defaultApp(1, null);
    }

    private void defaultApp(final int id, final String spaceId) {
        server.json("/k/v1/app.json?id=" + id, app(id, "Sales", spaceId, "carol"));
        server.json("/k/v1/app/acl.json?app=" + id, acl(everyone(true)));
        server.json("/k/v1/record/acl.json?app=" + id, acl());
        server.json("/k/v1/field/acl.json?app=" + id, fieldAcl());
        server.json("/k/v1/app/settings.json?app=" + id, settings("title"));
        server.records(id, record(1, text("title", "First deal"), text("memo", "call back")));
    }

    // ===== documents =====

    @Test
    public void test_documentOfARecord() {
        server.records(1, record(5, field("number", "RECORD_NUMBER", "\"SALES-5\""), text("title", "Big deal"),
                field("body", "MULTI_LINE_TEXT", "\"line one\\nline two\""),
                field("rich", "RICH_TEXT", "\"<div>Hello <b>world</b></div><div>A &amp; B &lt;c&gt;&nbsp;&#x3042;&#12356;</div>\""),
                field("amount", "NUMBER", "\"1200\""), field("tags", "CHECK_BOX", "[\"red\",\"blue\"]"),
                field("owners", "USER_SELECT", "[{\"code\":\"dave\",\"name\":\"Dave D\"},{\"code\":\"eve\",\"name\":\"Eve E\"}]"),
                field("files", "FILE", "[{\"name\":\"quote.pdf\",\"fileKey\":\"k1\",\"size\":\"1\"}]"), field("due", "DATE", "null"),
                field("lines", "SUBTABLE", "[{\"id\":\"9\",\"value\":{" + text("item", "Widget") + "}}]"),
                field("Created by", "CREATOR", "{\"code\":\"alice\",\"name\":\"Alice A\"}"),
                field("Updated by", "MODIFIER", "{\"code\":\"Bob\",\"name\":\"Bob B\"}"),
                field("Created", "CREATED_TIME", "\"2026-01-02T03:04:00Z\""),
                field("Updated", "UPDATED_TIME", "\"2026-02-03T04:05:00Z\"")));

        crawl(params());

        assertEquals("documents", 1, callback.size());
        final Map<String, Object> doc = doc("/k/1/show#record=5");
        assertEquals("url", server.url() + "/k/1/show#record=5", doc.get("url"));
        assertEquals("title", "Big deal", doc.get("title"));
        assertEquals("app_id", "1", doc.get("app_id"));
        assertEquals("app_name", "Sales", doc.get("app_name"));
        assertEquals("record_id", "5", doc.get("record_id"));
        assertEquals("creator", "Alice A", doc.get("creator"));
        assertEquals("modifier", "Bob B", doc.get("modifier"));
        assertEquals("created", Date.from(Instant.parse("2026-01-02T03:04:00Z")), doc.get("created"));
        assertEquals("updated", Date.from(Instant.parse("2026-02-03T04:05:00Z")), doc.get("updated"));
        assertNull("password", doc.get("secret"));
        final String content = (String) doc.get("content");
        for (final String expected : new String[] { "SALES-5", "Big deal", "line one\nline two", "Hello world\nA & B <c> \u3042\u3044",
                "1200", "red, blue", "Dave D, Eve E", "quote.pdf", "Widget", "Alice A", "Bob B" }) {
            assertTrue(expected + " in " + content, content.contains(expected));
        }
        for (final String unexpected : new String[] { "<", "&amp;", "k1", "null" }) {
            assertFalse(unexpected + " in " + content, content.replace("<c>", "").contains(unexpected));
        }
        assertFalse("record id and revision are not content: " + content, content.lines().anyMatch(l -> "7".equals(l)));
    }

    @Test
    public void test_titleFallsBackToTheAppAndRecord() {
        server.json("/k/v1/app/settings.json?app=1", settings("number"));
        server.records(1, record(1, field("number", "RECORD_NUMBER", "\"1\""), text("memo", "x")));
        crawl(params());
        assertEquals("a record number is no title", "Sales #1", doc(APP_1).get("title"));
    }

    @Test
    public void test_titleWithoutAValue() {
        server.records(1, record(1, text("title", " "), text("memo", "x")));
        crawl(params());
        assertEquals("title", "Sales #1", doc(APP_1).get("title"));
    }

    @Test
    public void test_allRecordsAreRead() {
        server.records(1, IntStream.rangeClosed(1, 1001).mapToObj(i -> record(i, text("title", "t" + i))).toArray(String[]::new));
        crawl(params());
        assertEquals("documents", 1001, callback.size());
        assertEquals("pages, the last one empty", 4, server.count("/k/v1/records.json"));
    }

    @Test
    public void test_recordListingWhichDoesNotAdvanceFails() {
        server.on("/k/v1/records.json", ok(array("records", record(1, text("title", "t")))));
        assertTrue("fails", fails(params()).contains("Failed to crawl"));
    }

    // ===== permissions =====

    @Test
    public void test_everyoneIsEveryKintoneUser() {
        // not the suspended frank, gina without the kintone service, nor Administrator
        assertEquals("readers", List.of("1Bob", "1alice", "1carol", "1dave", "1eve"), readers(everyone(true)));
    }

    @Test
    public void test_firstMatchingRowDecides() {
        assertEquals("deny above allow", List.of("1carol", "1dave", "1eve"), readers(row("GROUP", "team", false, false), everyone(true)));
    }

    @Test
    public void test_allowAboveDeny() {
        assertEquals("allow above deny", List.of("1Bob"),
                readers(row("USER", "Bob", false, true), row("GROUP", "team", false, false), everyone(false)));
    }

    @Test
    public void test_noMatchingRowMeansNoAccess() {
        assertEquals("readers", List.of("1alice"), readers(row("USER", "alice", false, true)));
    }

    @Test
    public void test_organizationWithoutSubOrganizations() {
        assertEquals("readers", List.of("1dave"), readers(row("ORGANIZATION", "sales", false, true)));
    }

    @Test
    public void test_organizationWithSubOrganizations() {
        assertEquals("readers", List.of("1carol", "1dave", "1eve"), readers(row("ORGANIZATION", "hq", true, true)));
    }

    @Test
    public void test_creatorRow() {
        assertEquals("readers", List.of("1carol"), readers(row("CREATOR", null, false, true)));
    }

    @Test
    public void test_recordWithoutReadersIsNotIndexed() {
        server.json("/k/v1/app/acl.json?app=1", acl(everyone(false)));
        crawl(params(), "kintone.roles");
        assertEquals("documents", 0, callback.size());
    }

    @Test
    public void test_defaultPermissionsAndPermissionsFieldAreAdded() {
        server.json("/k/v1/app/acl.json?app=1", acl(row("USER", "alice", false, true)));
        crawl(params("default_permissions", "{group}audit"));
        assertEquals("roles", List.of("1alice", "2audit", "Rconfig"), roles(APP_1));
    }

    @Test
    public void test_guestRoleIsWarnedAbout() {
        final List<String> warnings = warnings(() -> crawl(params("default_permissions", "{role}guest")));
        assertEquals(warnings.toString(), 1, warnings.stream().filter(m -> m.contains("guest role")).count());
    }

    @Test
    public void test_guestRoleInThePermissionsFieldIsWarnedAbout() {
        final List<String> warnings = warnings(() -> crawl(params(), "kintone.roles", "Rguest"));
        assertEquals(warnings.toString(), 1, warnings.stream().filter(m -> m.contains("guest role")).count());
    }

    @Test
    public void test_userNamedByEmail() {
        server.listing("/v1/users.json", "users", user("alice", "Alice@Example.com", true), user("Bob", "", true),
                user("carol", null, true), user("dave", "shared@example.com", true), user("eve", "Shared@example.com", true),
                user("gina", "x\\y@example.com", true));
        server.listing("/v1/users/services.json", "users", service("alice", "kintone"), service("Bob", "kintone"),
                service("carol", "kintone"), service("dave", "kintone"), service("eve", "kintone"), service("gina", "kintone"));
        crawl(params("user_name", "email"));
        // the case is kept; no address, an ambiguous one and one with a backslash name nobody
        assertEquals("roles", List.of("1Alice@Example.com", "Rconfig"), roles(APP_1));
    }

    @Test
    public void test_usersAreReadToTheEnd() {
        final String[] users = IntStream.range(0, 250).mapToObj(i -> user("u" + i, "", true)).toArray(String[]::new);
        server.listing("/v1/users.json", "users", users);
        server.listing("/v1/users/services.json", "users",
                IntStream.range(0, 250).mapToObj(i -> service("u" + i, "kintone")).toArray(String[]::new));
        server.listing("/v1/group/users.json?code=team", "users", users);
        assertEquals("readers", 250, readers(row("GROUP", "team", false, true)).size());
    }

    @Test
    public void test_unknownGroupFailsTheCrawl() {
        // even below the row which decides for everyone
        server.json("/k/v1/app/acl.json?app=1", acl(everyone(true), row("GROUP", "gone", false, false)));
        fails(params());
        assertEquals("documents", 0, callback.size());
        assertEquals("failure", List.of(server.url() + "/k/1/"), failures);
    }

    @Test
    public void test_unknownOrganizationFailsTheCrawl() {
        server.json("/k/v1/app/acl.json?app=1", acl(row("ORGANIZATION", "gone", true, false), everyone(true)));
        fails(params());
        assertEquals("documents", 0, callback.size());
    }

    @Test
    public void test_unknownEntityTypeFailsTheCrawl() {
        server.json("/k/v1/app/acl.json?app=1", acl(row("ROLE", "x", false, false), everyone(true)));
        assertTrue("type", fails(params()).contains("ROLE"));
        assertEquals("documents", 0, callback.size());
    }

    @Test
    public void test_rowWithoutViewFlagFailsTheCrawl() {
        server.json("/k/v1/app/acl.json?app=1", acl(everyone(true).replace("\"recordViewable\":true", "\"x\":true")));
        fails(params());
        assertEquals("documents", 0, callback.size());
    }

    @Test
    public void test_memberWithoutALoginNameFailsTheCrawl() {
        // a shortened member list would let a user slip past the row which denies the group
        server.json("/k/v1/app/acl.json?app=1", acl(row("GROUP", "team", false, false), everyone(true)));
        server.listing("/v1/group/users.json?code=team", "users", "{\"name\":\"Alice\"}");
        fails(params());
        assertEquals("group", 0, callback.size());

        server.json("/k/v1/app/acl.json?app=1", acl(row("ORGANIZATION", "sales", false, false), everyone(true)));
        server.listing("/v1/organization/users.json?code=sales", "userTitles", "{\"title\":null}");
        fails(params());
        assertEquals("organization", 0, callback.size());
    }

    @Test
    public void test_creatorRowWithoutACreatorFailsTheCrawl() {
        server.json("/k/v1/app.json?id=1", "{\"appId\":\"1\",\"name\":\"Sales\",\"spaceId\":null}");
        server.json("/k/v1/app/acl.json?app=1", acl(row("CREATOR", null, false, false), everyone(true)));
        fails(params());
        assertEquals("documents", 0, callback.size());
    }

    @Test
    public void test_cellsOfATableInRichTextStayApart() {
        server.records(1, record(1, field("rich", "RICH_TEXT", "\"<table><tr><td>one</td><td>two</td></tr></table>\"")));
        crawl(params());
        assertEquals("content", "one\ntwo", ((String) doc(APP_1).get("content")).replaceAll("\n+", "\n"));
    }

    @Test
    public void test_appWithoutSpaceAsksForNoSpace() {
        crawl(params());
        assertEquals("space", 0, server.count("/k/v1/space.json"));
    }

    @Test
    public void test_publicSpaceDoesNotRestrict() {
        defaultApp(1, "3");
        server.json("/k/v1/space.json?id=3", space(false, false));
        assertEquals("readers", 5, readers(everyone(true)).size());
        assertEquals("members", 0, server.count("/k/v1/space/members.json"));
    }

    @Test
    public void test_privateSpaceIsIntersected() {
        defaultApp(1, "3");
        server.json("/k/v1/space.json?id=3", space(true, false));
        server.json("/k/v1/space/members.json?id=3",
                array("members", member("USER", "alice", false), member("ORGANIZATION", "sales", true)));
        assertEquals("readers", List.of("1alice", "1dave", "1eve"), readers(everyone(true)));
    }

    @Test
    public void test_privateSpaceWithAGroupMember() {
        defaultApp(1, "3");
        server.json("/k/v1/space.json?id=3", space(true, false));
        server.json("/k/v1/space/members.json?id=3", array("members", member("GROUP", "team", false)));
        assertEquals("readers", List.of("1Bob"), readers(row("USER", "alice", false, false), everyone(true)));
    }

    @Test
    public void test_guestSpaceAppFailsTheCrawl() {
        defaultApp(1, "3");
        server.json("/k/v1/space.json?id=3", space(false, true));
        assertTrue("guest", fails(params()).contains("guest space"));
        assertEquals("documents", 0, callback.size());
    }

    @Test
    public void test_unreadableSpaceFailsTheCrawl() {
        defaultApp(1, "3");
        server.on("/k/v1/space.json?id=3", error(403, "GAIA_SP01"));
        assertTrue("code", fails(params()).contains("GAIA_SP01"));
        assertEquals("documents", 0, callback.size());
    }

    @Test
    public void test_appWithRecordPermissionsIsSkipped() {
        defaultApp(2, null);
        server.json("/k/v1/record/acl.json?app=1", "{\"rights\":[{\"filterCond\":\"\",\"entities\":[]}]}");
        final List<String> warnings = warnings(() -> crawl(params("apps", "1,2")));
        assertEquals("documents", 1, callback.size());
        assertEquals("app", "2", callback.getDataMaps().get(0).get("app_id"));
        assertEquals(warnings.toString(), 1, warnings.stream().filter(m -> m.contains("record permissions")).count());
        assertTrue("records of app 1 are not read",
                server.requests().stream().noneMatch(r -> "/k/v1/records.json".equals(r.path()) && "1".equals(r.params().get("app"))));
    }

    @Test
    public void test_fieldsWithPermissionsAreLeftOut() {
        server.json("/k/v1/field/acl.json?app=1", fieldAcl("title", "salary", "inner", "table2", "group1", "Created"));
        server.json("/k/v1/app/form/layout.json?app=1",
                "{\"layout\":[{\"type\":\"ROW\",\"fields\":[{\"code\":\"memo\"}]},{\"type\":\"GROUP\",\"code\":\"group1\",\"layout\":"
                        + "[{\"type\":\"ROW\",\"fields\":[{\"type\":\"NUMBER\",\"code\":\"grouped\"}]}]}]}");
        server.records(1,
                record(1, text("title", "secret title"), text("salary", "secret salary"), text("grouped", "secret group"),
                        field("table", "SUBTABLE",
                                "[{\"id\":\"1\",\"value\":{" + text("inner", "secret inner") + "," + text("item", "nail") + "}}]"),
                        field("table2", "SUBTABLE", "[{\"id\":\"2\",\"value\":{" + text("other", "secret table") + "}}]"),
                        field("Created", "CREATED_TIME", "\"2026-01-02T03:04:00Z\""), text("memo", "open")));

        crawl(params());

        final Map<String, Object> doc = doc(APP_1);
        final String content = (String) doc.get("content");
        assertFalse(content, content.contains("secret") || content.contains("2026"));
        assertTrue(content, content.contains("open") && content.contains("nail"));
        assertEquals("title", "Sales #1", doc.get("title"));
        assertNull("created", doc.get("created"));
    }

    @Test
    public void test_layoutIsNotReadWithoutFieldPermissions() {
        crawl(params());
        assertEquals("layout", 0, server.count("/k/v1/app/form/layout.json"));
    }

    @Test
    public void test_unreadablePermissionsFailTheCrawl() {
        for (final String route : new String[] { "/k/v1/app/acl.json?app=1", "/k/v1/record/acl.json?app=1",
                "/k/v1/field/acl.json?app=1" }) {
            defaultApp(1, null);
            server.on(route, error(403, "CB_NO02"));
            assertTrue(route, fails(params()).contains("CB_NO02"));
            server.json(route, "{}");
            fails(params());
            assertEquals(route, 0, callback.size());
        }
    }

    // ===== without roles =====

    @Test
    public void test_withoutARoleScriptNothingIsAskedAboutPermissions() {
        defaultApp(1, "3");
        crawl(params("user_name", "", "default_permissions", "{group}audit"), null, "Rconfig");
        assertEquals("roles", List.of("Rconfig"), roles(APP_1));
        for (final String path : new String[] { "/v1/users.json", "/v1/users/services.json", "/k/v1/app/acl.json", "/k/v1/record/acl.json",
                "/k/v1/field/acl.json", "/k/v1/space.json" }) {
            assertEquals(path, 0, server.count(path));
        }
    }

    @Test
    public void test_userNameIsRequiredForRoles() {
        assertTrue("missing", fails(params("user_name", "")).contains("user_name"));
        assertTrue("unknown", fails(params("user_name", "login")).contains("user_name"));
        assertEquals("requests", 0, server.requests().size());
    }

    @Test
    public void test_keepExpiresDocsIsOffOnlyForRoles() {
        assertEquals("roles", "false", keepExpiresDocs(Map.of(ROLE, "kintone.roles"), Map.of()));
        assertNull("no roles", keepExpiresDocs(Map.of("title", "kintone.title"), Map.of()));
        assertEquals("set by the config", "true", keepExpiresDocs(Map.of(ROLE, "kintone.roles"), Map.of("keep_expires_docs", "true")));
    }

    private String keepExpiresDocs(final Map<String, String> scriptMap, final Map<String, String> parameterMap) {
        final DataStoreParams initParamMap = new DataStoreParams();
        final String[] seen = new String[1];
        final KintoneDataStore store = new KintoneDataStore() {
            @Override
            protected void storeData(final DataConfig dataConfig, final IndexUpdateCallback indexUpdateCallback,
                    final DataStoreParams paramMap, final Map<String, String> scripts, final Map<String, Object> defaultDataMap) {
                seen[0] = paramMap.getAsString("keep_expires_docs");
            }
        };
        final DataConfig config = new DataConfig() {
            @Override
            public Map<String, String> getHandlerScriptMap() {
                return scriptMap;
            }

            @Override
            public Map<String, String> getHandlerParameterMap() {
                return parameterMap;
            }

            @Override
            public Map<String, String> getConfigParameterMap(final ConfigName name) {
                return Map.of();
            }

            @Override
            public String[] getPermissions() {
                return new String[0];
            }

            @Override
            public String[] getVirtualHosts() {
                return new String[0];
            }
        };
        store.store(config, callback, initParamMap);
        return seen[0];
    }

    // ===== failures =====

    @Test
    public void test_missingAppFailsTheCrawlButNotTheOthers() {
        defaultApp(2, null);
        final String message = fails(params("apps", "9,2"));
        assertTrue(message, message.contains("9"));
        assertEquals("documents", 1, callback.size());
        assertEquals("failures", List.of(server.url() + "/k/9/"), failures);
    }

    @Test
    public void test_recordListingWithoutRecordsFails() {
        server.json("/k/v1/records.json", "{}");
        fails(params());
    }

    @Test
    public void test_documentWhichCannotBeIndexedFailsTheCrawl() {
        callback.failWith(new CrawlingAccessException("rejected"));
        assertTrue("message", fails(params()).contains("could not be indexed"));
        assertEquals("failures", List.of(server.url() + APP_1), failures);
    }

    @Test
    public void test_unreadableUsersFailTheCrawl() {
        server.on("/v1/users.json", error(401, "CB_WA01"));
        assertTrue("code", fails(params()).contains("CB_WA01"));
        assertEquals("documents", 0, callback.size());
    }

    @Test
    public void test_stoppedCrawlFails() {
        dataStore.stop();
        fails(params());
        assertEquals("documents", 0, callback.size());
    }

    // ===== requests =====

    @Test
    public void test_passwordAuthentication() {
        crawl(params());
        final String expected = Base64.getEncoder().encodeToString("crawler:p@ss:word".getBytes(StandardCharsets.UTF_8));
        assertTrue("requests", server.requests().stream().allMatch(r -> expected.equals(r.authorization())));
    }

    @Test
    public void test_busyServerIsRetried() {
        server.on("/k/v1/app.json?id=1", status(429, Map.of("Retry-After", "2")), status(503, Map.of()),
                ok(app(1, "Sales", null, "carol")));
        crawl(params());
        assertEquals("documents", 1, callback.size());
        assertEquals("waits", List.of(2000L, 2000L), sleeps);
    }

    @Test
    public void test_retriesAreLimited() {
        server.on("/k/v1/app.json?id=1", status(500, Map.of()));
        fails(params("max_retry_count", "1"));
        assertEquals("requests", 2, server.count("/k/v1/app.json"));
    }

    @Test
    public void test_redirectIsNotFollowed() {
        server.on("/k/v1/app.json?id=1", status(302, Map.of("Location", server.url() + "/elsewhere")));
        fails(params());
        assertEquals("redirected", 0, server.count("/elsewhere"));
    }

    @Test
    public void test_parametersAreChecked() {
        assertTrue("url", fails(params("url", "example.cybozu.com")).contains("url"));
        assertTrue("login_name", fails(params("login_name", "")).contains("login_name"));
        assertTrue("password", fails(params("password", "")).contains("password"));
        assertTrue("apps", fails(params("apps", "")).contains("apps"));
        assertTrue("apps", fails(params("apps", "1,sales")).contains("apps"));
        assertTrue("max_retry_count", fails(params("max_retry_count", "x")).contains("max_retry_count"));
        assertTrue("default_permissions", fails(params("default_permissions", "{role}")).contains("default_permissions"));
        assertEquals("requests", 0, server.requests().size());
    }

    private static List<String> warnings(final Runnable runnable) {
        final TestLogAppender appender = TestLogAppender.attachTo(KintoneDataStore.class);
        try {
            runnable.run();
            return appender.warnings();
        } finally {
            appender.detach();
        }
    }
}
