kintone Data Store for Fess
[![Java CI with Maven](https://github.com/codelibs/fess-ds-kintone/actions/workflows/maven.yml/badge.svg)](https://github.com/codelibs/fess-ds-kintone/actions/workflows/maven.yml)
==========================

> **Experimental.** This plugin is new, and its parameters and behaviour may change. Try it, and if
> something does not work as you expect, or you miss a feature, please tell us in
> [Issues](https://github.com/codelibs/fess-ds-kintone/issues).

## Overview

kintone Data Store is an extension for Fess Data Store Crawling. It indexes the records of the kintone
apps you list, and can limit each document to the users who may view it.

It needs Fess 15.11 or later: an older Fess removes the documents of earlier crawls when a crawl
fails.

## Installation

There is no released version yet. Build the jar with `mvn package`, place it in
`$FESS_HOME/app/WEB-INF/plugin` (`/usr/share/fess/app/WEB-INF/plugin` for a package install) and
restart Fess.

## Preparing kintone

The plugin signs in with the login name and password of a user. Create a user for it, and give it:

- the right to view all records and fields of every app to be indexed;
- for [permissions](#permissions), the right to manage each of those apps, which reading their
  permissions requires;
- membership of each private space which holds one of the apps.

**Such a user is a powerful account**; the plugin only reads. Password authentication does not work
for a user with two-factor authentication. Where cybozu.com allows signing in with SAML only, just
cybozu.com administrators can use password authentication. Basic authentication and client
certificates are not supported, and an IP address restriction has to let the Fess server in.

## Crawling Setting

Create the configuration under Crawler > Data Store, with `KintoneDataStore` as the handler name.

Parameter:

```
url=https://example.cybozu.com
login_name=fess-crawler
password=<its password>
apps=1,2
user_name=code
```

Script:

```
url=kintone.url
title=kintone.title
content=kintone.content
digest=kintone.content
last_modified=kintone.updated
role=kintone.roles
```

### Script fields

| Field | Description |
| --- | --- |
| `kintone.url` | The page of the record. |
| `kintone.title` | The value of the title field of the app, or `<app name> #<record ID>`. |
| `kintone.content` | The values of the fields of the record, one per line. |
| `kintone.app_id`, `kintone.app_name` | The app. |
| `kintone.record_id` | The record ID. |
| `kintone.creator`, `kintone.modifier` | The names of who created and last changed the record. |
| `kintone.created`, `kintone.updated` | Dates. |
| `kintone.roles` | The roles of those who may see the document; see [Permissions](#permissions). |

## Parameters

| Parameter | Description | Default |
| --- | --- | --- |
| `url` | The URL of your kintone domain. It is also the base of the document URLs. | |
| `login_name` | The login name of the user who crawls. | |
| `password` | The password of that user. | |
| `apps` | Comma-separated app IDs: the number in the URL of an app, `/k/<app ID>/`. | |
| `user_name` | What a Fess user is called: `code` (the login name) or `email`. Required when a script uses `kintone.roles`. | |
| `default_permissions` | Permissions such as `{role}admin`, added to `kintone.roles`. | |
| `max_retry_count` | Retries of a failed request. | `3` |
| `connection_timeout`, `read_timeout` | Milliseconds. | `10000`, `30000` |

`password` is not visible to scripts, and Fess encrypts it.

## What is indexed

One document for each record, made of its fields, the fields inside tables included. Rich text is
indexed without its markup, a file field as the names of its files.

**Not indexed:** record comments, the contents of attached files, related records lists and the threads
of spaces. If you need one of them, please ask in
[Issues](https://github.com/codelibs/fess-ds-kintone/issues).

## Permissions

The plugin offers who may see a document as `kintone.roles`, and the script decides whether to use it:

```
role=kintone.roles
```

`kintone.roles` holds:

- the users who may view the records of the app (see below);
- `default_permissions`;
- the **Permissions** field of the data config.

There are no group roles. A record for which this list is empty is not indexed.

**Remove `{role}guest` from the Permissions field.** A new data config has it by default, and it is
added to `kintone.roles` like the rest of the field, so the records are searchable by everyone until it
is removed. A crawl logs a warning when the field or `default_permissions` holds a guest role.

### Who gets a role

- Users who are active and use kintone. Guest users and suspended users get none.
- **App permissions:** the first row which matches a user decides whether they may view records. A user
  whom no row matches may not. The rows can name users, groups, everyone, organizations with or
  without those below them, and the creator of the app.
- **Private spaces:** an app in a private space is limited to the members of the space. **Apps in guest
  spaces are not supported**, and make the crawl fail.
- **Record permissions:** an app which has any is skipped as a whole, with a warning, and its documents
  of earlier crawls are removed.
- **Field permissions:** a field with permissions is left out for everyone, the fields of a field group
  with permissions included.

`user_name` says which name of a kintone user matches the name Fess knows. It has to match with the same
case.

| `user_name` | Name | Notes |
| --- | --- | --- |
| `code` | The login name | Where Fess users are named by their cybozu.com login name, for example from the same directory. |
| `email` | The email address of the user | A user without one, or who shares it with another active user, gets no role. |

Permission changes take effect at the next crawl.

### Without `kintone.roles`

Without a script value which refers to `kintone.roles`, a document has just the **Permissions** field,
and **no permission of kintone is read or applied**: every field of every record of the listed apps is
indexed, those with record or field permissions too, and found by whoever that field names.
`user_name` is not needed, and `default_permissions` has no effect.

### What you have to check

The API does not tell the plugin the following, so it cannot apply them:

- **App groups.** The kintone system administration can deny the use of all apps of an app group to some
  users. **Do not list an app whose app group denies anyone**: those users would still find its records
  in Fess.
- **Access between organizations.** **"Block access between organizations" of cybozu.com has to be
  off.** When it is on, the user who crawls may see only a part of the members of an organization or
  group, and a user missing from a row which denies access could be allowed by a later one.
- **Dynamic groups.** If an app's permissions deny a group whose members are decided by conditions, check
  that those users do not find the app's records in Fess.

## Failures and revocation

Every crawl reads everything. When an app, a permission, a space, a list of users or a list of records
cannot be read, or a document cannot be indexed, the crawl fails, so Fess keeps the documents of the
previous crawls. The crawler job still ends as `ok`; see the failure URLs and the crawler log.

When a script uses `kintone.roles`, `keep_expires_docs=false` is set unless the data config sets it, so a
crawl which succeeds removes the documents which were not read, including those with the roles of a
user whose access was revoked. **While crawls fail, those documents stay searchable until they
expire** (the cleanup period, 3 days by default), so watch the failure URLs.

## Request limits

kintone limits the API requests of each app per day. A crawl takes a few requests per app, and one for
each 500 records.

## Limitations

- Found by fewer people than in kintone: nobody finds the records of an app with record permissions, or
  what is in a field with permissions, even those kintone allows. The cybozu.com `Administrator` account
  gets no role; use `default_permissions` for administrators.
- No incremental crawl.
