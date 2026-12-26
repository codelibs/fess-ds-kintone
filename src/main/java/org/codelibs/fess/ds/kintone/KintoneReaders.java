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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codelibs.fess.exception.DataStoreException;
import org.codelibs.fess.helper.SystemHelper;
import org.codelibs.fess.util.ComponentUtil;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Who may view the records of an app, derived from its app permissions and its space the way kintone
 * derives it. Record and field permissions are not handled here.
 */
public class KintoneReaders {

    private static final Logger logger = LogManager.getLogger(KintoneReaders.class);

    private static final String EVERYONE = "everyone";

    /** What a kintone user is called in Fess. */
    public enum UserName {
        /** The login name of the user. */
        CODE,
        /** The mail address of the user. */
        EMAIL
    }

    /** A row of the app permissions. */
    private record Row(Set<String> members, boolean viewable) {
    }

    private final KintoneClient client;

    /** The Fess role of each active kintone user, keyed by login name. */
    private final Map<String, String> users = new LinkedHashMap<>();

    private final Map<String, Set<String>> groups = new HashMap<>();

    private final Map<String, Set<String>> organizations = new HashMap<>();

    /** The parent of each organization, or an empty string; read when first needed. */
    private Map<String, String> parents;

    /**
     * Reads the active users of kintone.
     *
     * @param client the client
     * @param userName what a user is called in Fess
     */
    public KintoneReaders(final KintoneClient client, final UserName userName) {
        this.client = client;
        final Set<String> kintoneUsers = new HashSet<>();
        client.forEach("/v1/users/services.json", "users", user -> {
            final JsonNode services = user.path("services");
            services.forEach(service -> {
                if ("kintone".equals(service.asText())) {
                    kintoneUsers.add(user.path("code").asText());
                }
            });
        });
        final List<JsonNode> active = new ArrayList<>();
        client.forEach("/v1/users.json", "users", user -> {
            if (user.path("valid").asBoolean(false)) {
                active.add(user);
            }
        });

        final String field = userName == UserName.CODE ? "code" : "email";
        // two accounts with one name cannot be told apart in Fess
        final Map<String, Long> names = active.stream()
                .collect(Collectors.groupingBy(user -> user.path(field).asText("").trim().toLowerCase(Locale.ROOT), Collectors.counting()));
        final SystemHelper systemHelper = ComponentUtil.getSystemHelper();
        final List<String> guestRoles = ComponentUtil.getFessConfig().getSearchGuestRoleList();
        for (final JsonNode user : active) {
            final String code = user.path("code").asText("");
            if (!kintoneUsers.contains(code)) {
                continue;
            }
            final String name = user.path(field).asText("").trim();
            // Fess drops everything up to a backslash from such a name, which would name someone else
            final String role = name.isEmpty() || name.contains("\\") || names.get(name.toLowerCase(Locale.ROOT)) > 1 ? null
                    : systemHelper.getSearchRoleByUser(name);
            if (role == null || guestRoles.contains(role)) {
                logger.warn("The kintone user {} has no name of its own which can be a user role and is left out.",
                        user.path("id").asText());
            } else {
                users.put(code, role);
            }
        }
    }

    /**
     * Returns who may view the records of an app. Whatever cannot be evaluated fails, so that no row is
     * passed over.
     *
     * @param appId the app
     * @param app the app as returned by {@code /k/v1/app.json}
     * @return the Fess roles of its readers
     */
    public List<String> of(final String appId, final JsonNode app) {
        final List<Row> rows = new ArrayList<>();
        client.getArray("/k/v1/app/acl.json?app=" + appId, "rights").forEach(right -> {
            final JsonNode viewable = right.path("recordViewable");
            if (!viewable.isBoolean()) {
                throw new DataStoreException("kintone did not say whether a row of the app permissions allows viewing.");
            }
            final JsonNode entity = right.path("entity");
            final Set<String> members =
                    "CREATOR".equals(entity.path("type").asText()) ? creator(app) : members(entity, right.path("includeSubs"));
            rows.add(new Row(members, viewable.asBoolean()));
        });
        final Set<String> readers = users.keySet()
                .stream()
                .filter(code -> rows.stream().filter(row -> row.members().contains(code)).findFirst().map(Row::viewable).orElse(false))
                .collect(Collectors.toCollection(LinkedHashSet::new));

        final JsonNode spaceId = app.path("spaceId");
        if (spaceId.isMissingNode()) {
            throw new DataStoreException("kintone did not say whether the app belongs to a space.");
        }
        if (!spaceId.isNull()) {
            restrictToSpace(KintoneClient.encode(spaceId.asText()), readers);
        }
        return readers.stream().map(users::get).distinct().toList();
    }

    /** The creator of an app; the login name is empty when it is no longer a user. */
    private static Set<String> creator(final JsonNode app) {
        final JsonNode code = app.path("creator").path("code");
        if (!code.isTextual()) {
            throw new DataStoreException("kintone did not return the creator of the app.");
        }
        return Set.of(code.asText());
    }

    /** The login name of a user of a listing. A list which misses one would let a user slip past a row which denies it. */
    private static String loginName(final JsonNode user) {
        final String code = user.path("code").asText("");
        if (code.isEmpty()) {
            throw new DataStoreException("kintone did not return the login name of a user.");
        }
        return code;
    }

    /** The apps of a private space are for its members. */
    private void restrictToSpace(final String spaceId, final Set<String> readers) {
        final JsonNode space = client.get("/k/v1/space.json?id=" + spaceId);
        final JsonNode isGuest = space.path("isGuest");
        final JsonNode isPrivate = space.path("isPrivate");
        if (!isGuest.isBoolean() || !isPrivate.isBoolean()) {
            throw new DataStoreException("kintone did not say what kind of space " + spaceId + " is.");
        }
        if (isGuest.asBoolean()) {
            throw new DataStoreException("Apps of a guest space are not supported.");
        }
        if (!isPrivate.asBoolean()) {
            return;
        }
        final Set<String> members = new HashSet<>();
        client.getArray("/k/v1/space/members.json?id=" + spaceId, "members")
                .forEach(member -> members.addAll(members(member.path("entity"), member.path("includeSubs"))));
        readers.retainAll(members);
    }

    private Set<String> members(final JsonNode entity, final JsonNode includeSubs) {
        final String type = entity.path("type").asText();
        final String code = entity.path("code").asText("");
        if (code.isEmpty()) {
            throw new DataStoreException("kintone did not return the code of an entry of the type " + type + ".");
        }
        return switch (type) {
        case "USER" -> Set.of(code);
        case "GROUP" -> EVERYONE.equals(code) ? users.keySet() : group(code);
        case "ORGANIZATION" -> {
            if (!includeSubs.isBoolean()) {
                throw new DataStoreException("kintone did not say whether the organization " + code + " includes those below it.");
            }
            yield organization(code, includeSubs.asBoolean());
        }
        default -> throw new DataStoreException("Unknown type of a permission entry: " + type);
        };
    }

    private Set<String> group(final String code) {
        return groups.computeIfAbsent(code, key -> {
            final Set<String> members = new HashSet<>();
            client.forEach("/v1/group/users.json?code=" + KintoneClient.encode(key), "users", user -> members.add(loginName(user)));
            return members;
        });
    }

    private Set<String> organization(final String code, final boolean includeSubs) {
        if (parents == null) {
            final Map<String, String> map = new HashMap<>();
            client.forEach("/v1/organizations.json", "organizations",
                    organization -> map.put(organization.path("code").asText(), organization.path("parentCode").asText("")));
            parents = map;
        }
        if (!parents.containsKey(code)) {
            throw new DataStoreException("kintone lists no organization " + code + ".");
        }
        if (!includeSubs) {
            return directMembers(code);
        }
        final Set<String> codes = new LinkedHashSet<>();
        codes.add(code);
        boolean added = true;
        while (added) {
            added = false;
            for (final Map.Entry<String, String> entry : parents.entrySet()) {
                added |= codes.contains(entry.getValue()) && codes.add(entry.getKey());
            }
        }
        final Set<String> members = new HashSet<>();
        codes.forEach(child -> members.addAll(directMembers(child)));
        return members;
    }

    private Set<String> directMembers(final String code) {
        return organizations.computeIfAbsent(code, key -> {
            final Set<String> members = new HashSet<>();
            client.forEach("/v1/organization/users.json?code=" + KintoneClient.encode(key), "userTitles",
                    entry -> members.add(loginName(entry.path("user"))));
            return members;
        });
    }
}
