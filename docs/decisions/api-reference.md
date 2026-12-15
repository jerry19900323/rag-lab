# RAG Lab API Reference

## Overview

RAG Lab provides authentication, health, document preview, durable indexing, document metadata,
keyword search, and administrator model-configuration APIs.

Local base URL:

```text
http://localhost:8080
```

All request and response bodies use UTF-8. JSON timestamps use ISO 8601 UTC format, for example
`2026-11-01T07:30:00Z`.

## Authentication

The captcha and login endpoints and all `/api/health/**` endpoints are public. Every other `/api/**`Knowledge base 和 Mode 是必选项
endpoint requires an opaque Redis-backed bearer token:

```http
Authorization: Bearer <accessToken>
```

A missing, expired, invalid, or disabled-user session returns `401 Unauthorized`:

```json
{
  "error": "Authentication is required"
}
```

## Common Conventions

### Content Types

- JSON requests and responses use `application/json`.
- File uploads use `multipart/form-data`.
- Successful logout has no response body.

### Error Response

Expected failures use this JSON shape:

```json
{
  "error": "A human-readable description of the failure"
}
```

| Status | Meaning |
| --- | --- |
| `400 Bad Request` | Invalid request, captcha, file, chunk settings, or pagination. |
| `401 Unauthorized` | Missing/invalid session or incorrect username/password. |
| `403 Forbidden` | The user lacks administrator rights or the required knowledge-base read/maintain grant. |
| `404 Not Found` | The requested document, department, user, knowledge base, or model connection does not exist. |
| `409 Conflict` | A name already exists or the same logical document is already being indexed or deleted. |
| `502 Bad Gateway` | Elasticsearch failed while storing, searching, or deleting document chunks. |
| `503 Service Unavailable` | A health-checked dependency is unavailable. |

### Pagination

Paginated endpoints accept zero-based `page` and `size` query parameters. `page` must not be
negative and `size` must be between `1` and `100`.

```json
{
  "items": [],
  "page": 0,
  "size": 20,
  "totalElements": 0,
  "totalPages": 0
}
```

### Character Offsets

Chunk offsets use zero-based, half-open ranges: `[startOffset, endOffset)`. The start character is
included and the end character is excluded, so `characterCount = endOffset - startOffset`.
Offsets refer to normalized content after optional UTF-8 BOM removal and line-ending conversion to LF.

## Endpoint Summary

| Method | Path | Authentication | Description |
| --- | --- | --- | --- |
| `GET` | `/api/health` | Public | Application liveness. |
| `GET` | `/api/health/elasticsearch` | Public | Elasticsearch readiness. |
| `GET` | `/api/health/infrastructure` | Public | MySQL and Redis readiness. |
| `GET` | `/api/auth/captcha` | Public | Create a one-time image captcha. |
| `POST` | `/api/auth/login` | Public | Validate captcha and credentials and create a session. |
| `GET` | `/api/auth/me` | Bearer | Return the current user. |
| `POST` | `/api/auth/logout` | Bearer | Revoke the current session. |
| `POST` | `/api/auth/password/change` | Bearer | Change the signed-in user's password and invalidate all existing sessions. |
| `GET` | `/api/departments` | Bearer | List departments for selectors. |
| `POST` | `/api/departments` | Admin bearer | Create a department. |
| `PUT` | `/api/departments/{departmentId}` | Admin bearer | Rename or enable/disable a department. |
| `DELETE` | `/api/departments/{departmentId}` | Admin bearer | Delete a department only after user assignments and knowledge-base grants are removed. |
| `GET` | `/api/admin/users` | Admin bearer | List users and their department assignments. |
| `POST` | `/api/admin/users` | Admin bearer | Create an internal user. |
| `PUT` | `/api/admin/users/{userId}` | Admin bearer | Change display name and role. |
| `PUT` | `/api/admin/users/{userId}/status` | Admin bearer | Enable or disable a user. |
| `PUT` | `/api/admin/users/{userId}/department` | Admin bearer | Assign a department. |
| `POST` | `/api/admin/users/{userId}/password/reset` | Admin bearer | Reset password and invalidate existing sessions. |
| `GET` | `/api/knowledge-bases` | Bearer | List readable libraries; admins see all. |
| `GET` | `/api/knowledge-bases/{knowledgeBaseId}` | Bearer | Get one library and its grants. |
| `POST` | `/api/knowledge-bases` | Admin bearer | Create a library. |
| `PUT` | `/api/knowledge-bases/{knowledgeBaseId}` | Admin bearer | Edit its name, description, review status, and institution grants. |
| `DELETE` | `/api/knowledge-bases/{knowledgeBaseId}` | Admin bearer | Delete an empty, non-default knowledge base. |
| `PUT` | `/api/knowledge-bases/{knowledgeBaseId}/authorization` | Admin bearer | Replace its read and maintain policy. |
| `POST` | `/api/documents/preview` | Bearer | Parse and chunk without persistence. |
| `POST` | `/api/documents/index` | Bearer | Parse, chunk, and persist a document generation. |
| `POST` | `/api/documents/index/async` | Bearer | Validate and prepare a file, then queue model analysis and indexing. |
| `GET` | `/api/documents/replacement-targets` | Bearer | Search documents in maintainable knowledge bases by filename. |
| `POST` | `/api/documents/{documentId}/index/async` | Maintain grant | Replace one selected, existing document asynchronously. |
| `GET` | `/api/documents/index-jobs/{jobId}` | Bearer | Inspect an asynchronous upload job when needed. |
| `GET` | `/api/documents` | Bearer | List indexed documents. |
| `GET` | `/api/documents/{documentId}` | Bearer | Get document metadata. |
| `PUT` | `/api/documents/{documentId}/knowledge-base` | Maintain grant on both bases | Move a document to another knowledge base; update only its MySQL binding. |
| `GET` | `/api/documents/{documentId}/ingestions` | Bearer | List ingestion attempts. |
| `POST` | `/api/documents/{documentId}/summary/rebuild` | Maintain grant | Rebuild a document summary. |
| `DELETE` | `/api/documents/{documentId}` | Maintain grant | Delete an indexed document, its chunks, and ingestion history. |
| `POST` | `/api/web-pages/preview` | Bearer | Fetch public HTML pages and preview chunks. |
| `POST` | `/api/web-pages/index` | Bearer | Fetch public HTML pages and persist their chunks. |
| `GET` | `/api/search` | Bearer | Search indexed chunks by configured embeddings, or by keyword when no embedding model is configured. |
| `POST` | `/api/search/test` | Bearer | Run a scoped document retrieval test without storing a conversation or generating a final answer. |
| `POST` | `/api/chat/ask` | Bearer | Generate a single chat reply or a document-grounded answer. |
| `POST` | `/api/chat/ask/stream` | Bearer | Stream retrieval progress, sources, and model tokens as SSE. |
| `POST` | `/api/chat/conversations` | Bearer | Start a new conversation and return its ID. |
| `GET` | `/api/chat/conversations` | Bearer | List the current user's active conversations. |
| `GET` | `/api/chat/conversations/page` | Bearer | Page through active conversations, most recently updated first, with question previews. |
| `GET` | `/api/chat/conversations/{conversationId}/messages` | Bearer | Read the stored turns of one conversation. |
| `GET` | `/api/chat/conversations/{conversationId}/messages/page` | Bearer | Page through completed turns; optional `order=newest` returns the most recent turns first. |
| `GET` | `/api/chat/conversations/{conversationId}/traces` | Bearer | Review recent question execution traces. |
| `DELETE` | `/api/chat/conversations/{conversationId}` | Bearer | Delete one conversation and its stored turns. |
| `GET` | `/api/admin/model-providers` | Admin bearer | List supported provider presets and purposes. |
| `GET` | `/api/admin/model-usage-types` | Admin bearer | List selectable model usage types. |
| `GET` | `/api/admin/model-connections` | Admin bearer | List saved connections, including API keys for editing. |
| `POST` | `/api/admin/model-connections` | Admin bearer | Save a provider connection; Cloudflare also saves its selected model ID and usage type. |
| `PUT` | `/api/admin/model-connections/{id}` | Admin bearer | Edit or disable a connection. |
| `DELETE` | `/api/admin/model-connections/{id}` | Admin bearer | Delete a connection only after its purpose assignments are cleared or reassigned. |
| `GET` | `/api/admin/model-connections/{id}/models` | Admin bearer | Load a live provider model list. |
| `POST` | `/api/admin/model-connections/{id}/test` | Admin bearer | Test provider catalog access. |
| `GET` | `/api/admin/model-assignments` | Admin bearer | Read model selection for each purpose. |
| `PUT` | `/api/admin/model-assignments/{purpose}` | Admin bearer | Bind or clear a model for one purpose. |

## Authentication API

### Create Captcha

Creates a one-time four-character captcha. The answer is stored as a hash in Redis and expires after
the configured captcha TTL, two minutes by default.

```http
GET /api/auth/captcha
```

Status: `200 OK`

```json
{
  "captchaId": "92fe9db6-8912-4b77-99ad-b61df1115e01",
  "imageDataUri": "data:image/png;base64,iVBORw0KGgoAAA...",
  "expiresInSeconds": 120
}
```

| Field | Type | Description |
| --- | --- | --- |
| `captchaId` | string | Identifier submitted with the login request. |
| `imageDataUri` | string | Browser-ready PNG data URI. Use it directly as an image `src`. |
| `expiresInSeconds` | integer | Remaining validity when the captcha is created. |

```shell
curl http://localhost:8080/api/auth/captcha
```

### Login

Consumes the captcha, validates an active MySQL user with BCrypt, and creates an opaque Redis session.
A captcha is consumed even when the username or password is incorrect.

```http
POST /api/auth/login
Content-Type: application/json
```

```json
{
  "username": "admin",
  "password": "your-password",
  "captchaId": "92fe9db6-8912-4b77-99ad-b61df1115e01",
  "captchaCode": "ABCD"
}
```

All four fields are required and must not be blank.

Status: `200 OK`

```json
{
  "accessToken": "BafDq4f0yY7sV3dQzXv8YlZp1q6WmA9N2kR5tU8xC0E",
  "tokenType": "Bearer",
  "expiresInSeconds": 43200,
  "user": {
    "userId": 1,
    "username": "admin",
    "displayName": "Administrator",
    "role": "ADMIN",
    "departmentId": null
  }
}
```

| Status | Condition | Example `error` |
| --- | --- | --- |
| `400` | Captcha missing, incorrect, expired, or already used. | `The captcha is invalid or has expired` |
| `401` | User does not exist, is disabled, or password is incorrect. | `The username or password is incorrect` |

The server creates a random opaque Bearer token in Redis on successful login. Its default TTL is
12 hours (`43200` seconds), configurable with `AUTH_SESSION_TTL`. The response reports the actual
configured TTL in `expiresInSeconds`. The TTL is fixed from creation; requests do not extend it.

```shell
curl -X POST http://localhost:8080/api/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"your-password","captchaId":"captcha-id","captchaCode":"ABCD"}'
```

### Get Current User

```http
GET /api/auth/me
Authorization: Bearer <accessToken>
```

Status: `200 OK`

```json
{
  "userId": 1,
  "username": "admin",
  "displayName": "Administrator",
  "role": "ADMIN",
  "departmentId": null
}
```

`departmentId` is a UUID or `null` for an account not assigned to a department. Login returns
the same user profile under `user`. Refresh `/api/auth/me` after an administrator changes the
user's department or role; the server checks the current account on every authenticated request.

### Logout

Deletes the current session from Redis. The token cannot be used afterward.

```http
POST /api/auth/logout
Authorization: Bearer <accessToken>
```

Status: `204 No Content`

```shell
curl -X POST http://localhost:8080/api/auth/logout \
  -H 'Authorization: Bearer session-token'
```

### Change the signed-in user's password

This endpoint checks the current password against the user's MySQL BCrypt hash, stores a hash of
the new password, and increments the account session version. The current token and all other
existing tokens for this user become invalid; the frontend should clear its token and return to
login after success. An administrator can separately reset another user's password using the
management endpoint below.

```http
POST /api/auth/password/change
Authorization: Bearer <accessToken>
Content-Type: application/json
```

```json
{"currentPassword":"current-password","newPassword":"new-long-password"}
```

`currentPassword` must be nonblank. `newPassword` must contain at least 6 characters. Status:
`204 No Content`, with an empty response body. A missing or expired token returns `401`; an
incorrect current password or invalid new password returns `400` with the common `error` body.

```shell
curl -X POST http://localhost:8080/api/auth/password/change \
  -H 'Authorization: Bearer session-token' -H 'Content-Type: application/json' \
  -d '{"currentPassword":"current-password","newPassword":"new-long-password"}'
```

## Departments, Users, and Knowledge-Base Authorization

All endpoints in this section require `Authorization: Bearer <accessToken>`. Only
`GET /api/departments` and the knowledge-base read endpoints are available to ordinary authenticated
users. All writes and `/api/admin/users` reads require `role: "ADMIN"`; a direct unauthorized call
returns `403 {"error":"..."}`. The UI should use `/api/auth/me` to choose which controls to show,
but the server is authoritative. IDs for departments and knowledge bases are UUID strings.

### Frontend management flow and policy

1. On sign-in, use `/api/auth/me` for `role` and `departmentId`; load `/api/departments` for labels.
2. On the admin page, load `/api/admin/users` and `/api/knowledge-bases`. Create or edit
   departments and assign each user a department. The knowledge-base Create/Edit form includes
   name, description, company-readable flag, review status (`legacyReviewRequired`), and
   read/maintain institution grants. Submit the
   full form in one POST or PUT; there is no separate Authorization button. Refresh after save.
3. On document upload, web import, document list, and chat pages, load `/api/knowledge-bases`.
   Use `canRead` for read selection and `canMaintain` for upload, summary rebuild, and delete
   controls. Administrators have `canRead: true` and `canMaintain: true` on every library,
   including libraries marked `legacyReviewRequired: true`. Show the review status in the
   management list.

`companyReadable: true` grants content read to active internal users, including users with no
department. For ordinary users, an active department with a `READ` or `MAINTAIN` grant can read;
only `MAINTAIN` grants upload, web indexing, summary rebuild, and delete. Active administrators
bypass department grants and review status for all content operations. Disabled departments do not
confer grants to ordinary users; disabled users cannot authenticate. Department reassignment or policy changes affect the
next request without requiring a new login. Existing documents belong to the default library,
named `Default Knowledge Base`
(`00000000-0000-0000-0000-000000000000`). That library starts with
`legacyReviewRequired: true`: ordinary users cannot read or maintain the default library until an
administrator sets the review status to `false`. Administrators can access it immediately. New
libraries start private for ordinary users except for grants supplied in the Create request.

### Departments

`GET /api/departments` returns `200 OK` and a JSON array, possibly `[]`, ordered by name. This
read endpoint requires a bearer token but not admin role. Each entry has:

```json
{"departmentId":"11111111-1111-4111-8111-111111111111","name":"Finance","status":"ACTIVE","createdAt":"2026-11-28T10:00:00Z","updatedAt":"2026-11-28T10:00:00Z"}
```

| Method and path | Admin JSON request | Success | Validation and errors |
| --- | --- | --- | --- |
| `POST /api/departments` | `{"name":"Finance"}` | `201 Created`, department object | Name must be nonblank, 1–120 characters after trimming; duplicate name `409`. |
| `PUT /api/departments/{departmentId}` | `{"name":"Finance","status":"DISABLED"}` | `200 OK`, updated department object | Both fields required; status `ACTIVE` or `DISABLED`; unknown ID `404`, duplicate name `409`, invalid input `400`. |
| `DELETE /api/departments/{departmentId}` | No body | `204 No Content`, empty body | Admin only. Unknown ID `404`; blank ID `400`. If users or knowledge-base grants still reference the department, `409` with an actionable `error`. |

Deletion never removes users or knowledge-base grants automatically. Disabled users count as
assigned users, and grants on disabled departments still count. A grant is counted once per
knowledge base even if both `READ` and `MAINTAIN` exist. For example, with two assigned users
and grants on one knowledge base, the server returns:

```http
HTTP/1.1 409 Conflict
Content-Type: application/json
```

```json
{"error":"This department still has 2 assigned users and authorization grants on 1 knowledge base. First unassign or reassign the users and remove this department from those knowledge base policies before deleting it."}
```

Frontend deletion flow: show Delete beside each department and ask for confirmation. Call the
DELETE endpoint without a body. On `204`, remove it from the list and refresh department
selectors. On `409`, keep the row and display `error` verbatim; guide the administrator to use
`PUT /api/admin/users/{userId}/department` with another department ID or `null` for each user,
then update each affected library using
`PUT /api/knowledge-bases/{knowledgeBaseId}/authorization` without that department in either
grant array. On `404`, refresh the list. On other errors, keep the row and show the API error.
Disabling a department via PUT immediately removes its grants from effective access without
deleting users or stored grants. `GET` includes disabled entries; show their status in selectors.

```shell
curl -H 'Authorization: Bearer session-token' http://localhost:8080/api/departments
curl -X POST http://localhost:8080/api/departments \
  -H 'Authorization: Bearer session-token' -H 'Content-Type: application/json' \
  -d '{"name":"Finance"}'
```

### Users and department assignment

`GET /api/admin/users` returns `200 OK` and an array ordered by `userId`, including disabled
accounts. Every user response from the endpoints below has this shape; password hashes and tokens
are never returned:

```json
{"userId":2,"username":"alice","displayName":"Alice","status":"ACTIVE","role":"USER","departmentId":"11111111-1111-4111-8111-111111111111","accountSource":"INTERNAL","createdAt":"2026-11-28T10:00:00Z","updatedAt":"2026-11-28T10:00:00Z"}
```

| Method and path | Admin JSON request | Success | Validation and errors |
| --- | --- | --- | --- |
| `POST /api/admin/users` | `{"username":"alice","displayName":"Alice","password":"a-long-password","role":"USER","departmentId":"11111111-1111-4111-8111-111111111111"}` | `201 Created`, user object | Username 3–64 ASCII letters, digits, `.`, `_`, `-`; display name 1–128 characters; password at least 6 characters; role `USER` or `ADMIN`; department must exist and be active if supplied. Duplicate username `409`; invalid fields `400`, unknown department `404`. |
| `PUT /api/admin/users/{userId}` | `{"displayName":"Alice Chen","role":"ADMIN"}` | `200 OK`, user object | Both fields required; unknown user `404`, invalid fields `400`. |
| `PUT /api/admin/users/{userId}/status` | `{"status":"DISABLED"}` | `200 OK`, user object | `ACTIVE` or `DISABLED`; unknown user `404`, invalid status `400`. Disabling blocks the user's next authenticated request. |
| `PUT /api/admin/users/{userId}/department` | `{"departmentId":"11111111-1111-4111-8111-111111111111"}` | `200 OK`, user object | Department must exist and be active if supplied; unknown user/department `404`, inactive department `400`. The current implementation also accepts `null` to clear the assignment. |
| `POST /api/admin/users/{userId}/password/reset` | `{"password":"a-new-long-password"}` | `204 No Content`, empty body | Password at least 6 characters; unknown user `404`, invalid password `400`. Existing bearer sessions become invalid. |

There is no single-user GET or user delete endpoint. Use the list response for edit forms.

```shell
curl -H 'Authorization: Bearer session-token' http://localhost:8080/api/admin/users
curl -X PUT http://localhost:8080/api/admin/users/2/department \
  -H 'Authorization: Bearer session-token' -H 'Content-Type: application/json' \
  -d '{"departmentId":"11111111-1111-4111-8111-111111111111"}'
```

### Knowledge bases and authorization

`GET /api/knowledge-bases` returns `200 OK` and a JSON array. Ordinary users see only readable
bases; admins see all, including the default base marked for review.
`GET /api/knowledge-bases/{knowledgeBaseId}` returns `200 OK` for a visible base, `403` for a base that
exists but is not readable by a non-admin, and `404` for an unknown ID. Both read responses use
this view (timestamps are ISO 8601 UTC):

```json
{"knowledgeBaseId":"22222222-2222-4222-8222-222222222222","name":"Policies","description":"Company policies","createdAt":"2026-11-28T10:00:00Z","updatedAt":"2026-11-28T10:00:00Z","companyReadable":false,"legacyReviewRequired":false,"readDepartmentIds":["11111111-1111-4111-8111-111111111111"],"maintainDepartmentIds":[],"canRead":true,"canMaintain":false,"canManageAuthorization":false}
```

The example above is an ordinary user's view. `canRead` and `canMaintain` are calculated for the
current caller. Both are always `true` for an
active administrator, even without a department or when `legacyReviewRequired` is `true`. For
ordinary users, the department ID arrays describe saved grants; use `GET /api/departments` to
resolve names. A `MAINTAIN` grant implies read access even when the department is absent from
`readDepartmentIds`.

| Method and path | Admin JSON request | Success | Validation and errors |
| --- | --- | --- | --- |
| `POST /api/knowledge-bases` | `{"name":"Policies","description":"Company policies","companyReadable":false,"legacyReviewRequired":false,"readDepartmentIds":[],"maintainDepartmentIds":["11111111-1111-4111-8111-111111111111"]}` | `201 Created`, knowledge-base object without capability flags | One transaction creates the base and saves its review status and grants. Name 1–120 characters; description at most 1000; `companyReadable` required for the combined form; omitted `legacyReviewRequired` defaults to `false`; grant IDs must be active departments. Duplicate name `409`, invalid input `400`, unknown department `404`. The old name-only request remains supported and creates a private base without grants. |
| `PUT /api/knowledge-bases/{knowledgeBaseId}` | Same complete body as POST | `200 OK`, knowledge-base object without capability flags | One transaction updates name, description, review status and read/maintain grants. Omitted `legacyReviewRequired` preserves the current status; omitted or `null` arrays clear grants. Unknown base/department `404`, duplicate name `409`, invalid input `400`. The old name-and-description-only request remains supported and preserves the review status. |
| `DELETE /api/knowledge-bases/{knowledgeBaseId}` | No body | `204 No Content`, empty body | Admin only. The default base and any base containing documents return `409`; the latter includes the bound document count and instructs the caller to move or delete them. Unknown ID `404`; malformed ID `400`. Department grants are removed with the base. |
| `PUT /api/knowledge-bases/{knowledgeBaseId}/authorization` | `{"companyReadable":false,"readDepartmentIds":["11111111-1111-4111-8111-111111111111"],"maintainDepartmentIds":[]}` | `200 OK`, knowledge-base object without capability flags | `companyReadable` required. The review status is preserved. Both arrays replace the old grants; omit or send `null` to clear. IDs must be UUIDs of active departments; malformed/inactive ID `400`, unknown department/base `404`. |

For a knowledge base with two documents, the deletion response is `409 Conflict`:

```json
{"error":"This knowledge base still has 2 bound documents. Move them to another knowledge base or delete them before deleting this knowledge base."}
```

The write response has `knowledgeBaseId`, `name`, `description`, `createdAt`, `updatedAt`,
`companyReadable`, `legacyReviewRequired`, `readDepartmentIds`, and `maintainDepartmentIds`.
After any write, refetch the GET view to get fresh capability flags. A review status of `true`
blocks ordinary users' read and maintenance even when grants are present. The separate
`PUT /api/knowledge-bases/{knowledgeBaseId}/authorization` remains available for existing API
clients, but the management UI uses the combined Create/Edit form. Delete is available only for
empty, non-default bases; it never deletes documents. Move a document with
`PUT /api/documents/{documentId}/knowledge-base`; uploading with the same `documentId` and a
different `knowledgeBaseId` is rejected.

```shell
curl -H 'Authorization: Bearer session-token' http://localhost:8080/api/knowledge-bases
curl -X PUT http://localhost:8080/api/knowledge-bases/22222222-2222-4222-8222-222222222222/authorization \
  -H 'Authorization: Bearer session-token' -H 'Content-Type: application/json' \
  -d '{"companyReadable":false,"readDepartmentIds":["11111111-1111-4111-8111-111111111111"],"maintainDepartmentIds":[]}'
curl -X DELETE http://localhost:8080/api/knowledge-bases/22222222-2222-4222-8222-222222222222 \
  -H 'Authorization: Bearer session-token'
```

### Permission errors on content APIs

All document reads, ingestion-history reads, passage search, and document-grounded chat use the
current caller's readable bases. Upload, web indexing, summary rebuild, and delete require
`MAINTAIN` on the target base. If a caller supplies an existing but unauthorized base or document,
the server returns `403`; unknown IDs return `404`. When no selector is supplied, search and chat
use only the caller's authorized documents; an empty scope yields no search results, not a global
search. Previous conversation turns whose sources are no longer readable are excluded from reused
history and message views. Page controls should reflect current `canRead`/`canMaintain` flags and
handle `403` after grants change. Content permissions are checked server-side on each request.

The schema is created by Flyway on application startup: V11 creates libraries and attaches
existing documents to the default base; V12 creates departments, user department/session fields,
library policy fields, and department grants. A frontend does not create these tables.

## Health API

### Application Health

```http
GET /api/health
```

Status: `200 OK`

```json
{
  "status": "UP"
}
```

### Elasticsearch Health

```http
GET /api/health/elasticsearch
```

Status is `200 OK` when Elasticsearch responds, otherwise `503 Service Unavailable`.

```json
{
  "status": "UP",
  "message": null
}
```

### Infrastructure Health

Checks MySQL and Redis. Status is `200 OK` when both dependencies are available, otherwise
`503 Service Unavailable`.

```http
GET /api/health/infrastructure
```

```json
{
  "status": "UP",
  "components": {
    "mysql": {"status": "UP", "message": null},
    "redis": {"status": "UP", "message": null}
  }
}
```

## Document API

Supported formats are TXT, Markdown, PDF, DOCX, PPTX, XLSX, HTML, and HTM. Text formats must use
UTF-8. PDFs must contain a text layer; OCR is not currently provided. Legacy `.doc`, `.ppt`, and
`.xls` files are not supported. The maximum document file size is 50 MB (50 MiB); the
multipart request limit is 51 MB to allow room for form fields and multipart boundaries.
Oversized uploads return `413 Payload Too Large` with
`{"error":"Upload exceeds the 50 MB file or 51 MB request limit"}`.

Document types include `TEXT`, `MARKDOWN`, `PDF`, `DOCX`, `PPTX`, `XLSX`, and `HTML`.

### Preview Document Chunks

Parses, normalizes, and chunks a document without writing to MySQL or Elasticsearch.

```http
POST /api/documents/preview
Authorization: Bearer <accessToken>
Content-Type: multipart/form-data
```

| Form field | Type | Required | Default | Constraints |
| --- | --- | --- | --- | --- |
| `file` | file | Yes | None | Supported, non-empty file; maximum file size 50 MB. |
| `maxCharacters` | integer | No | `800` | Between `100` and `10000`. |
| `overlapCharacters` | integer | No | `100` | Non-negative and smaller than `maxCharacters`. |

Status: `200 OK`

```json
{
  "fileName": "notes.md",
  "documentType": "MARKDOWN",
  "characterCount": 1240,
  "chunkCount": 2,
  "maxCharacters": 800,
  "overlapCharacters": 100,
  "chunks": [
    {
      "index": 0,
      "startOffset": 0,
      "endOffset": 756,
      "characterCount": 756,
      "content": "# Example document\n\nDocument content...",
      "sourceReferences": [
        {
          "pageNumber": null,
          "slideNumber": null,
          "sheetName": null,
          "sectionTitle": "Example document",
          "elementType": "HEADING"
        }
      ]
    }
  ]
}
```

| Source reference field | Type | Description |
| --- | --- | --- |
| `pageNumber` | integer or null | One-based PDF page number. |
| `slideNumber` | integer or null | One-based PowerPoint slide number. |
| `sheetName` | string or null | Excel worksheet name. |
| `sectionTitle` | string or null | Nearest available section or heading. |
| `elementType` | string | Source kind such as `TEXT`, `PAGE`, `SLIDE`, `ROW`, `HEADING`, `PARAGRAPH`, `TABLE`, `HTML_BLOCK`, or `TABLE_ROW`. |
| `sourceUrl` | string or null | Public source URL for a fetched web page. |
| `sourceTitle` | string or null | HTML title of a fetched web page. |
| `webPageNumber` | integer or null | One-based position in the followed pagination sequence. |

```shell
curl -X POST http://localhost:8080/api/documents/preview \
  -H 'Authorization: Bearer session-token' \
  -F 'file=@notes.md' \
  -F 'maxCharacters=800' \
  -F 'overlapCharacters=100'
```

### Index Document

Parses and chunks a document, generates a short file-level description, records its lifecycle
in MySQL, and replaces the current document generation in Elasticsearch. A Redis lock prevents
concurrent indexing of the same logical document. The document-level summary is generated
independently of user questions. A configured `DOCUMENT_SUMMARY` model is used first, otherwise
`ANSWER`, then `CHAT`. Short documents are sent in full within the configured input window. Longer
documents are divided into ordered text windows, summarized separately, then synthesized while
retaining section labels. If a model is unavailable or a window fails, a source-derived locator may
be stored with `FALLBACK` or `PARTIAL` status; it is never labeled as a complete model summary. The
summary is a search locator, not final-answer evidence. Final answers must use retrieved original
Chunk text.

After summary generation, the backend makes a separate best-effort Metadata extraction request,
prioritizing `INFORMATION_EXTRACTION`, then falling back to `DOCUMENT_SUMMARY` → `ANSWER` → `CHAT`.
It processes bounded windows
across the entire parsed document, rather than sampling only the beginning, middle, and end.
Returned source values are checked against the parsed text; unsupported optional values are
omitted. Missing model text, invalid JSON, or a failed window does not fail ingestion. The persisted
`coverage_status` is `PARTIAL` when one or more windows fail. Without a configured model, the
filename is recorded as a `FILE_NAME` title fallback and document type is `UNKNOWN`.

Business Metadata is separate from `document_summary`. It contains optional title/source,
document type, language codes, topics, keywords, entities and aliases, document subjects, time
references, applicability, extensible attributes, and extraction coverage. The title source is
`ORIGINAL`, `GENERATED`, or `FILE_NAME`; uncertain content fields are omitted. The summary remains
the fluent document locator. Both summary and a separate structured-Metadata description can find
candidate profiles; neither is sent as final answer evidence. Document-derived claims are
supported by retrieved original Chunk text.

Summary generation state is stored as `document_summary_status` (`GENERATED`, `PARTIAL`, or
`FALLBACK`) and `document_summary_coverage` (`FULL`, `PARTIAL`, or `UNKNOWN`). These values report
input processing coverage, not factual certainty. They are returned as `summaryStatus` and
`summaryCoverage` by upload and document query APIs. MySQL stores business and system Metadata as
separate nullable JSON fields. System Metadata comes
from the ingestion path and includes the document ID, ingestion generation as `document_version`,
source type, safe source reference, filename, MIME type, ingestion time, and content hash. Existing
root Elasticsearch fields continue to carry document ID, ingestion generation, filename, parser
format (`documentType`), hash, and indexed time; `systemMetadata` stores the separated logical
system view. The business `document_type` is the semantic class, distinct from the parser format.
V8 adds the business Metadata column, V9 adds the system Metadata column, and V10 adds summary
state columns. Existing rows remain valid with null state and are searchable. The migrations do not
backfill or reprocess old documents. Elasticsearch mapping updates are additive; existing
documents without these fields remain searchable.

The indexed Chunk `content` remains the parsed original text and is used for citations. A separate
`retrievalText` is built from a short, evidence-based context prefix (title, explicitly identified
document subject, and current section) plus the original text. Embeddings use `retrievalText`; the
prefix is also recorded in local Chunk Metadata. Existing chunk boundaries and source references
are unchanged. Document-wide entities are not copied into each Chunk's local entity list.

To rebuild all indexed content, upload the source again with the same `documentId`. For a summary-only
refresh, call `POST /api/documents/{documentId}/summary/rebuild`. It regenerates the summary from
currently indexed original Chunk text and updates only the document profile and SQL summary fields;
it does not re-embed or rewrite ordinary Chunks. A batch can call this endpoint once per document ID.
Existing documents need no migration or upload to remain searchable; their summary state is `null`
until refreshed.

The default exact-filter registry is `title,topics,keywords`. To add dynamic business fields,
set `RAG_METADATA_FILTERABLE_FIELDS` to a comma-separated list of lower_snake_case keys, for
example `title,topics,keywords,project_name,system_name`. Unregistered fields remain stored in
document Metadata but cannot be used as filters. System identifiers such as document IDs,
ingestion IDs, tenant IDs, and owner IDs are never accepted as model-generated Metadata filters.

```http
POST /api/documents/index
Authorization: Bearer <accessToken>
Content-Type: multipart/form-data
```

| Form field | Type | Required | Default | Constraints |
| --- | --- | --- | --- | --- |
| `file` | file | Yes | None | Same constraints as preview. |
| `documentId` | string | No | Generated ID | Trimmed; maximum 200 characters. Reusing an ID replaces its current ES generation. |
| `knowledgeBaseId` | UUID string | No | Default knowledge base for a new document | Target base. Ordinary users require `MAINTAIN`; administrators can use any base. If `documentId` already exists and this field is omitted, its existing base is used. Supplying a different base for an existing document returns `400`. |
| `maxCharacters` | integer | No | `800` | Between `100` and `10000`. |
| `overlapCharacters` | integer | No | `100` | Non-negative and smaller than `maxCharacters`. |

Status: `201 Created`

```json
{
  "documentId": "doc-8b0a9db7",
  "ingestionId": "ing-5ee39f20",
  "fileName": "notes.md",
  "documentType": "MARKDOWN",
  "documentHash": "43c5f6a7b8c9d0e1...",
  "characterCount": 1240,
  "chunkCount": 2,
  "knowledgeBaseId": "22222222-2222-4222-8222-222222222222",
  "summary": "Project notes describing access approval and staff responsibilities.",
  "summaryStatus": "GENERATED",
  "summaryCoverage": "FULL",
  "indexedAt": "2026-11-01T07:30:00Z"
}
```

| Status | Condition | Example `error` |
| --- | --- | --- |
| `409` | Another request is indexing the same `documentId`. | `Document ... is already being indexed` |
| `502` | Embedding generation or Elasticsearch persistence failed. Summary model failures are recorded as `PARTIAL`/`FALLBACK` and do not fail ingestion. | `Embedding provider request failed` or an Elasticsearch error. |

```shell
curl -X POST http://localhost:8080/api/documents/index \
  -H 'Authorization: Bearer session-token' \
  -F 'file=@notes.md' \
  -F 'knowledgeBaseId=22222222-2222-4222-8222-222222222222' \
  -F 'documentId=company-handbook'
```

### Asynchronous Document Upload

`POST /api/documents/index/async` accepts the same multipart fields and authorization rules as
`POST /api/documents/index`. It hashes, parses, validates, and chunks the file during the request,
then queues Metadata extraction, summary generation, Embedding, Elasticsearch publication, and
the MySQL completion update. Before returning `202`, it creates the document and ingestion records
with `PROCESSING` status. The request returns after the job is accepted; `202` does **not** mean the
document is searchable. The synchronous endpoint above remains available.

Hashing, parsing, and Chunk splitting still run in the upload request, so their time is included
before `202`. The model calls and index publication, which normally dominate processing time,
run in the background.

```http
POST /api/documents/index/async
Authorization: Bearer <accessToken>
Content-Type: multipart/form-data
```

```http
HTTP/1.1 202 Accepted
Location: /api/documents/index-jobs/11111111-1111-4111-8111-111111111111
```

```json
{"jobId":"11111111-1111-4111-8111-111111111111","status":"QUEUED","documentId":"doc-8b0a9db7","ingestionId":"ing-5ee39f20","knowledgeBaseId":"22222222-2222-4222-8222-222222222222","error":null,"submittedAt":"2026-12-10T10:00:00Z","startedAt":null,"finishedAt":null}
```

`GET /api/documents/index-jobs/{jobId}` is available for troubleshooting but is not required for
the document list. The job owner or an
administrator can read its status; other users receive `404`. Status is `QUEUED`, `RUNNING`,
`SUCCEEDED`, or `FAILED`. `documentId` and `ingestionId` are allocated when the job is accepted.
On failure, `error` contains a safe summary; inspect
server logs using `jobId` for details. A missing or expired job returns `404`. Job records expire
after 24 hours by default (`RAG_INDEX_ASYNC_JOB_TTL`). A full worker queue returns `503` and does
not accept the upload. The default pool has two workers and 16 waiting jobs, configurable with
`RAG_INDEX_ASYNC_THREADS` and `RAG_INDEX_ASYNC_QUEUE_CAPACITY`.

For the manual refresh flow, the upload page calls the async endpoint and treats `202` as accepted.
The user refreshes the document list with `GET /api/documents`; its existing `status` field shows
`PROCESSING` while queued or running and changes to `COMPLETED` or `FAILED` after background work.
No automatic polling is needed. The file itself is no longer needed by the client after `202`;
server-side parsing has already finished. The existing page's synchronous
`POST /api/documents/index` flow continues to work without changes.

### Search and Replace an Existing Document

The user searches by visible filename and selects a specific result. The client submits that
result's `documentId`; neither the filename nor the file hash identifies the replacement target.
Same-name files remain separate documents. The backend rechecks existence and maintenance
permission when the replacement is submitted.

```http
GET /api/documents/replacement-targets?document=handbook&page=0&size=20
Authorization: Bearer <accessToken>
```

The response is the same paginated `DocumentSummary` shape as `GET /api/documents`, but only
documents in knowledge bases the caller can **maintain** are returned. `document` is an optional,
case-insensitive filename substring; `knowledgeBaseId` can narrow the results to one maintainable
base. Results include `documentId`, `fileName`, `knowledgeBaseId`, `status`, and `updatedAt`, so
clients can distinguish duplicate names. Resolve the knowledge base's display name from
`GET /api/knowledge-bases`. A `PROCESSING` result is visible but cannot be replaced
until its current ingestion ends; submitting it returns `409`.

```http
POST /api/documents/{documentId}/index/async
Authorization: Bearer <accessToken>
Content-Type: multipart/form-data
```

Multipart fields: required `file`; optional `maxCharacters` and `overlapCharacters`, with the
same defaults and limits as `POST /api/documents/index/async`. The knowledge base is taken from
the selected document. The response is the same `202` job object and `Location` header as the
new-document async upload. A missing or deleted selected document returns `404`; insufficient
maintenance permission returns `403`; concurrent ingestion returns `409`. The backend never
creates a new document through this replacement route.

Each replacement receives a new `ingestionId`. The old `currentIngestionId` stays active while
the new version is processed. ES writes and refreshes the complete new generation first; the
MySQL completion transaction then changes `currentIngestionId`, status, summary, and Metadata
together. Search filters by the current ingestion. A durable cleanup task removes old ES
generations after a 60-second grace period and retries on failure. If ES staging or the database
switch fails, the old generation remains current. The old generation's ingestion history remains
in MySQL, but its ES content is eventually removed and is not a browsable past version.

Frontend integration for replacement: add a filename search that calls the replacement-targets
endpoint, show filename plus knowledge base and update time to distinguish duplicates, keep the
selected result's `documentId` internally, and upload the new file to that ID's replacement route.
Disable selection while `status` is `PROCESSING`. After `202`, show the accepted state and let the
user manually refresh the document list; no polling is required. New-document upload continues to
use `POST /api/documents/index/async` without a selected ID.

### List Documents

```http
GET /api/documents?page=0&size=20&document=handbook
Authorization: Bearer <accessToken>
```

| Query parameter | Required | Default | Description |
| --- | --- | --- | --- |
| `page` | No | `0` | Zero-based page number. |
| `size` | No | `20` | Page size between `1` and `100`. |
| `document` | No | None | Case-insensitive substring match against `fileName`. Leading and trailing whitespace is ignored. |
| `knowledgeBaseId` | No | All readable bases | Restrict to one readable base; an unauthorized existing base returns `403`. |

When `document` is omitted or blank, documents from the caller's readable bases are returned.
Pagination totals reflect both the filename filter and the authorization scope.

Status: `200 OK`

```json
{
  "items": [
    {
      "documentId": "company-handbook",
      "knowledgeBaseId": "22222222-2222-4222-8222-222222222222",
      "fileName": "handbook.pdf",
      "documentType": "PDF",
      "documentHash": "43c5f6a7b8c9d0e1...",
      "characterCount": 9200,
      "chunkCount": 14,
      "summary": "Employee handbook covering access approval and staff responsibilities.",
      "summaryStatus": "GENERATED",
      "summaryCoverage": "FULL",
      "currentIngestionId": "ing-5ee39f20",
      "status": "COMPLETED",
      "createdAt": "2026-11-01T07:20:00Z",
      "updatedAt": "2026-11-01T07:30:00Z"
    }
  ],
  "page": 0,
  "size": 20,
  "totalElements": 1,
  "totalPages": 1
}
```

Document status values are `PROCESSING`, `COMPLETED`, or `FAILED`. `summaryStatus` and
`summaryCoverage` can be `null` for older records until refreshed. `FALLBACK` and `PARTIAL` mean the
stored summary has incomplete model coverage and should be treated only as a locator.
After an asynchronous upload is accepted, this same list contains the document with
`status: "PROCESSING"`; refreshing the list later reads the completed state. If a replacement of an
already indexed document fails, its previous successful ingestion remains current and the document
returns to `COMPLETED`; `GET /api/documents/{documentId}/ingestions` shows the failed new attempt.

For a **new** document that has not completed indexing, the list and detail response have the same
shape. Values already known after parsing are present: `documentId`, `knowledgeBaseId`, `fileName`,
`documentType`, `documentHash`, `characterCount`, `chunkCount`, `status`, `createdAt`, and `updatedAt`.
The fields `currentIngestionId`, `summary`, `summaryStatus`, and `summaryCoverage` are `null` until
indexing completes. Example item immediately after `202`:

```json
{
  "documentId": "doc-8b0a9db7",
  "knowledgeBaseId": "22222222-2222-4222-8222-222222222222",
  "fileName": "notes.md",
  "documentType": "MARKDOWN",
  "documentHash": "43c5f6a7b8c9d0e1...",
  "characterCount": 1240,
  "chunkCount": 2,
  "currentIngestionId": null,
  "status": "PROCESSING",
  "summary": null,
  "summaryStatus": null,
  "summaryCoverage": null,
  "createdAt": "2026-12-10T10:00:00Z",
  "updatedAt": "2026-12-10T10:00:00Z"
}
```

After background indexing succeeds, the same row has `status: "COMPLETED"`, the new
`currentIngestionId`, and generated summary fields. Summary generation can still use its documented
`PARTIAL` or `FALLBACK` result without failing the whole ingestion. If initial indexing fails,
`status` becomes `FAILED` and the completion-only fields remain `null`. When replacing an existing
completed document, the old generation and its summary fields remain visible while the replacement
is `PROCESSING`; successful completion replaces them together.

### Rebuild a Document Summary

Regenerates the summary from the current indexed original Chunks without replacing their embeddings.
Ordinary users require `MAINTAIN` on the document's knowledge base; administrators can rebuild any document summary.
The operation is safe to repeat and requires a completed ingestion with indexed source text.

```http
POST /api/documents/{documentId}/summary/rebuild
Authorization: Bearer <accessToken>
```

Example response:

```json
{
  "documentId": "doc-8b0a9db7",
  "documentVersion": "ing-5ee39f20",
  "summary": "Project notes describing access approval and staff responsibilities.",
  "status": "GENERATED",
  "coverage": "FULL",
  "processedWindows": 2,
  "totalWindows": 2
}
```

Each summary window is requested once; failed or incomplete output is logged and handled by the
existing marked fallback, without repeating the same model request. Summary limits are configurable through `DOCUMENT_SUMMARY_INPUT_WINDOW_CHARACTERS` (default
`10000`), `DOCUMENT_SUMMARY_OUTPUT_TOKENS` (`1200`), `DOCUMENT_SUMMARY_MAX_OUTPUT_CHARACTERS`
(`5000`), and `DOCUMENT_SUMMARY_REFERENCE_CHARACTERS` (`500`).

```shell
curl 'http://localhost:8080/api/documents?page=0&size=20&document=handbook' \
  -H 'Authorization: Bearer session-token'
```

### Get Document

```http
GET /api/documents/{documentId}
Authorization: Bearer <accessToken>
```

Status: `200 OK`. The response is one document object using the same fields as `items[]` in the list
response, including the same `PROCESSING` status and nullable completion-only fields described
above. It is available immediately after an accepted asynchronous upload. Requires read access to
its knowledge base; an existing unauthorized document returns `403`.

Status: `404 Not Found` when the ID does not exist:

```json
{
  "error": "Document missing-id was not found"
}
```

### Change a Document's Knowledge Base

This endpoint changes **only** `rag_documents.knowledge_base_id` and its `updated_at` timestamp
in MySQL. File name, contents, chunks, vectors, summary, and ingestion history remain unchanged.
Elasticsearch does not store the knowledge-base binding; search scopes use document IDs derived
from the current MySQL binding. A document must always belong to one knowledge base.

```http
PUT /api/documents/{documentId}/knowledge-base
Authorization: Bearer <accessToken>
Content-Type: application/json

{"knowledgeBaseId":"22222222-2222-4222-8222-222222222222"}
```

`documentId` is the exact existing document ID; `knowledgeBaseId` is the target knowledge base
UUID and cannot be null or blank. An ordinary user needs maintenance grants on **both** the current
and target knowledge bases. Administrators can move documents between any two bases. Sending the current
knowledge base ID is a successful no-op. The operation shares the document lock used by indexing
and deletion. The response is `200 OK` with the updated document object, including the new
`knowledgeBaseId` and `updatedAt`.

| Status | Condition | Frontend behavior |
| --- | --- | --- |
| `400` | Missing or invalid target ID, or invalid document ID. | Keep the form open and show `error`. |
| `403` | An ordinary user lacks a maintenance grant on the source or target base. | Refresh permissions; keep the document unchanged. |
| `404` | Document or target base no longer exists. | Refresh documents and knowledge-base options. |
| `409` | The document is being indexed, deleted, or moved; or its binding changed concurrently. | Show `error`, refresh the document, and allow retry. |

For the Documents list or detail edit form, display document ID, file name, status, and current
knowledge base as read-only context. Offer a target selector containing only bases with
`canMaintain: true`; do not offer an empty value. Submit only `knowledgeBaseId`. After `200`,
refresh the document and list; a document moved out of the active knowledge-base filter should
disappear from that list. If the request fails, preserve the selection and show the API `error`.

### List Document Ingestions

```http
GET /api/documents/{documentId}/ingestions?page=0&size=20
Authorization: Bearer <accessToken>
```

Requires read access to the document's knowledge base; an existing unauthorized document returns
`403`.

Status: `200 OK`

```json
{
  "items": [
    {
      "ingestionId": "ing-5ee39f20",
      "documentId": "company-handbook",
      "documentHash": "43c5f6a7b8c9d0e1...",
      "status": "COMPLETED",
      "characterCount": 9200,
      "chunkCount": 14,
      "errorMessage": null,
      "startedAt": "2026-11-01T07:29:58Z",
      "completedAt": "2026-11-01T07:30:00Z"
    }
  ],
  "page": 0,
  "size": 20,
  "totalElements": 1,
  "totalPages": 1
}
```

`errorMessage` and `completedAt` can be `null` while processing. `errorMessage` can contain a safe
failure summary when status is `FAILED`.

### Delete an Indexed Document

Deletes one logical document, all of its indexed chunks, and its MySQL ingestion history. This
works for both uploaded files and indexed web pages. The service does not retain original upload
bytes, so there is no separate stored source file to remove. An ordinary user requires `MAINTAIN`
on the document's knowledge base through a department grant; an administrator can delete it.

```http
DELETE /api/documents/{documentId}
Authorization: Bearer <accessToken>
```

`documentId` is the exact ID returned by `POST /api/documents/index`,
`POST /api/web-pages/index`, or `GET /api/documents`. It must contain 1–200 characters. Do not
send an ingestion ID, filename, or web URL in its place. The request has no body.

Status: `204 No Content` after the search chunks and metadata are removed. The response body is
empty. Subsequent `GET /api/documents/{documentId}` returns `404`, and its chunks no longer
appear in `/api/search`.

| Status | Condition | Frontend behavior |
| --- | --- | --- |
| `401` | No valid login session. | Return to login. |
| `403` | The user lacks `MAINTAIN` on this document's base. | Hide the delete action; show access denied if attempted directly. |
| `404` | The document no longer exists. | Refresh the list and remove the stale row. |
| `409` | The document is being indexed or another delete holds its lock. | Keep the row and offer retry after the operation ends. |
| `502` | Elasticsearch did not delete all chunks. | Keep the row and show the error; metadata is retained so the request can be retried. |
| `503` | MySQL could not delete metadata after search chunks were removed. | Keep the row and retry later. Repeating the delete is safe: chunk deletion is idempotent. |

Error bodies use `{"error":"..."}`. For example, a search-index deletion failure returns
`{"error":"The document could not be deleted from the search index"}`. A successful delete
is permanent from this service; uploading the same file again creates a new document unless
the client explicitly supplies the same `documentId`.

**Frontend placement and interaction:**

| Page | When to show Delete | On confirm | On success |
| --- | --- | --- | --- |
| Document upload page | After indexing returns `201` and a `documentId`, show Delete on the indexed result card or its document list row. | Show the filename and a permanent-deletion warning; disable the button while the request runs. | Clear the indexed result and refresh the document list/count. |
| Document management list or detail | For an indexed document row/detail in a base with `canMaintain: true`. | Use that row's `documentId`; preserve current filter/page while loading. | Refresh the list; if the current page becomes empty, move to the previous page. Close a deleted detail view. |
| Search results | Only if that page intentionally offers document management actions. | Explain that deleting one document removes all its search hits. | Refresh the results for the same query. |
| Web page import result/list | After web indexing returns `201` with `document.documentId`. | Explain that this removes the local index and metadata, not the remote website. | Remove the imported item and refresh document/search lists. |

For a file merely selected in the browser, or a `POST /api/documents/preview` result, a
“Remove file” action only clears local form state; it must **not** call this API because no
indexed document exists. The same applies to `POST /api/web-pages/preview`.

Example frontend call after confirmation:

```javascript
const response = await fetch(`/api/documents/${encodeURIComponent(documentId)}`, {
  method: "DELETE",
  headers: { Authorization: `Bearer ${accessToken}` },
});
if (response.status === 204) {
  // Clear the indexed result, then refetch the current document list/search results.
} else {
  const { error } = await response.json();
  // Keep the item visible and display error; handle 401/403/404 as described above.
}
```

```shell
curl -X DELETE http://localhost:8080/api/documents/company-handbook \
  -H 'Authorization: Bearer session-token'
```

### Document Validation Errors

Preview and indexing can return `400 Bad Request` for these conditions:

| Condition | Example `error` |
| --- | --- |
| Missing filename | `The uploaded document must have a file name` |
| Unsupported extension | `Only .txt, .md, .markdown, .pdf, .docx, .pptx, .xlsx, .html, and .htm files are supported` |
| Empty file | `The uploaded document is empty` |
| No readable text | `The uploaded document does not contain readable text` |
| Invalid UTF-8 | `The document must use valid UTF-8 encoding` |
| Scanned/image-only PDF | `The PDF does not contain readable text; scanned PDFs require OCR` |
| Encrypted PDF | `Encrypted PDF documents are not supported` |
| Invalid maximum size | `maxCharacters must be between 100 and 10000` |
| Invalid overlap | `overlapCharacters must be non-negative and smaller than maxCharacters` |
| Invalid page | `page must not be negative` |
| Invalid page size | `size must be between 1 and 100` |

Uploads exceeding the multipart limit can be rejected by the web server before controller validation.

## Web Page Import API

Web imports fetch public static HTML and then reuse the normal parsing, chunking, MySQL lifecycle,
and Elasticsearch indexing pipeline. JavaScript-rendered content is not executed.

Both endpoints use the same request body:

```json
{
  "url": "https://example.com/articles",
  "followPagination": false,
  "maxPages": 10,
  "documentId": null,
  "maxCharacters": 800,
  "overlapCharacters": 100,
  "knowledgeBaseId": "22222222-2222-4222-8222-222222222222"
}
```

| Field | Type | Required | Default | Constraints |
| --- | --- | --- | --- | --- |
| `url` | string | Yes | None | Absolute public HTTP or HTTPS URL returning HTML. |
| `followPagination` | boolean | No | `false` | When true, follows same-origin static next-page links. |
| `maxPages` | integer | No | `10` | Between `1` and `50`. |
| `documentId` | string or null | No | Generated ID | Used by indexing; maximum 200 characters. |
| `maxCharacters` | integer | No | `800` | Between `100` and `10000`. |
| `overlapCharacters` | integer | No | `100` | Non-negative and smaller than `maxCharacters`. |
| `knowledgeBaseId` | UUID string or null | No | Default base for new indexed document | Used by `/index`; ordinary users require `MAINTAIN`, while administrators can use any base. If reusing a document ID and omitted, its existing base is used. A different base for an existing document returns `400`. Preview does not persist or authorize a target base. |

Pagination discovery first checks `rel="next"`, then common next-link labels including `Next`,
`Next page`, and `下一页`. Only links with the same scheme, host, and effective port as the first
fetched page are followed. Repeated URLs stop the crawl and `maxPages` is always enforced.

For safety, the importer rejects local, loopback, link-local, private, multicast, and non-HTTP(S)
destinations. Every redirect is revalidated. Requests default to a 5-second connection timeout,
15-second request timeout, five redirects, and a 2 MB maximum HTML response per page. Cookies and
authorization headers are not forwarded.

### Preview Web Pages

Fetches and chunks pages without writing to MySQL or Elasticsearch.

```http
POST /api/web-pages/preview
Authorization: Bearer <accessToken>
Content-Type: application/json
```

Status: `200 OK`

```json
{
  "requestedUrl": "https://example.com/articles",
  "paginationFollowed": true,
  "pages": [
    {
      "pageNumber": 1,
      "url": "https://example.com/articles",
      "title": "Articles"
    },
    {
      "pageNumber": 2,
      "url": "https://example.com/articles?page=2",
      "title": "Articles - Page 2"
    }
  ],
  "document": {
    "fileName": "example.com.html",
    "documentType": "HTML",
    "characterCount": 3200,
    "chunkCount": 5,
    "maxCharacters": 800,
    "overlapCharacters": 100,
    "chunks": []
  }
}
```

`document.chunks` uses the same complete chunk schema as document preview. Its source references
contain `sourceUrl`, `sourceTitle`, and `webPageNumber`.

```shell
curl -X POST http://localhost:8080/api/web-pages/preview \
  -H 'Authorization: Bearer session-token' \
  -H 'Content-Type: application/json' \
  -d '{"url":"https://example.com/articles","followPagination":true,"maxPages":10}'
```

### Index Web Pages

Fetches pages and persists the combined logical document through the normal ingestion lifecycle.

```http
POST /api/web-pages/index
Authorization: Bearer <accessToken>
Content-Type: application/json
```

Status: `201 Created`

```json
{
  "requestedUrl": "https://example.com/articles",
  "paginationFollowed": false,
  "pages": [
    {
      "pageNumber": 1,
      "url": "https://example.com/articles",
      "title": "Articles"
    }
  ],
  "document": {
    "documentId": "doc-8b0a9db7",
    "knowledgeBaseId": "22222222-2222-4222-8222-222222222222",
    "ingestionId": "ing-5ee39f20",
    "fileName": "example.com.html",
    "documentType": "HTML",
    "documentHash": "43c5f6a7b8c9d0e1...",
    "characterCount": 1600,
    "chunkCount": 3,
    "summary": "Articles from example.com about the imported topics.",
    "indexedAt": "2026-11-01T07:30:00Z"
  }
}
```

Download, URL-validation, HTML-content, response-size, and pagination validation failures return
`400 Bad Request` with the common error response. Indexing can additionally return `409 Conflict`
or `502 Bad Gateway` as described by the document indexing endpoint.

## Administrator Model Settings API

### Frontend page and expected behavior

Build a **Model Settings** page visible to users whose login or `/api/auth/me` response has
`user.role === "ADMIN"`. A non-admin request to any endpoint in this section returns `403`.
The page has two areas:

1. **Connections:** list saved providers, add a connection, edit its name or key, enable/disable
   or delete it, load its available models, and test catalog access. The connection list
   returns `apiKey` so the existing Edit action can prefill its password input. Show a Delete action
   on every saved connection row, with a confirmation dialog.
2. **Add or change a model:** choose one usage type, an enabled connection, and one model ID.
   For a new Cloudflare connection, submit both fields in `POST /api/admin/model-connections`.
   For an existing connection, save with `PUT /api/admin/model-assignments/{purpose}`. Each usage type has one selected
   model; saving another model for the same type replaces it. Show the current selections from
   `GET /api/admin/model-assignments`. To remove one selection, send both IDs as `null` through
   that same `PUT` endpoint. Allow manual model ID entry when the catalog is incomplete or
   unavailable, and label it as unverified.

The add flow uses these calls in order:

1. If the provider connection does not exist yet, save its name, provider, and API key with
   `POST /api/admin/model-connections`. For Cloudflare, the form must also ask for **usage type**
   and **model ID** and send both in this request. Keep the returned `connectionId`. If the
   connection already exists, select it from `GET /api/admin/model-connections`.
2. For an existing connection, call `GET /api/admin/model-connections/{id}/models` and choose
   a `modelId`. The form also lets the administrator enter a model ID manually. For a new
   Cloudflare connection, enter the model ID directly in the creation form; the model list
   becomes available after the connection has been saved.
3. For an existing connection, choose **one** `usageType` from
   `GET /api/admin/model-usage-types` and send the connection ID and model ID to
   `PUT /api/admin/model-assignments/{usageType}`. For a new Cloudflare connection, the first
   request already saves the model assignment; do not send this `PUT` again.
4. Refresh `GET /api/admin/model-assignments` and display the saved model next to its usage type.
   If that type already has a model, explain that saving will replace the existing selection.

On page load, request `/api/admin/model-providers`, `/api/admin/model-usage-types`,
`/api/admin/model-connections`, and `/api/admin/model-assignments`. Populate provider and usage
dropdowns from the responses. The model dropdown is loaded **after** a connection is saved,
using its ID and `GET /api/admin/model-connections/{id}/models`; “Refresh models” calls that endpoint again. Model lists are
queried live and may change. The response is not a promise that a particular model supports
every purpose; `supportedPurposes` describes the provider protocol, not each individual model.
The “Test connection” button tests access to the model catalog and displays `UP` plus the
number of discovered models. It does **not** invoke the selected chat or embedding model.

Each selected usage is stored as one row in `rag_model_assignments`, with `usage_type` as the
primary key. The backend resolves a model by that exact usage and ignores an unassigned or
disabled connection. When `EMBEDDING` is configured, new indexing and `/api/search` invoke that
model. `POST /api/chat/ask` uses `CHAT` for ordinary chat and `ANSWER` for document questions;
either purpose falls back to the other when its preferred assignment is absent or disabled.

### Server setup and provider presets

Set `MODEL_CONFIG_ENCRYPTION_KEY` to a base64-encoded 32-byte random key before saving API keys.
For example, generate a value with `openssl rand -base64 32` and place it in deployment secrets.
`application.yml` maps this environment variable to `rag.model-config.encryption-key`; in
IntelliJ IDEA, put `MODEL_CONFIG_ENCRYPTION_KEY=<value>` in the application's Run Configuration
environment variables, as with `DB_PASSWORD`. Do not paste the secret into the committed YAML.
Keep the same value across application restarts and instances; losing it makes stored provider
keys unreadable. Without it, saving a connection that requires an API key returns `503`. Stored
keys use AES-GCM encryption. Only the backend calls provider catalog endpoints. The page sends
the provider key to this backend once during creation or replacement; it never calls providers
directly or stores the key in browser storage.

The initial provider presets are:

| `provider` | Page label | Catalog source | Known model protocols | API key |
| --- | --- | --- | --- | --- |
| `OPENAI` | OpenAI | OpenAI models API | Chat, text embedding | Required |
| `DEEPSEEK` | DeepSeek | DeepSeek models API | Chat | Required |
| `DASHSCOPE` | Alibaba Cloud Model Studio (international) | International Model Studio models API | Chat, text embedding | Required |
| `ANTHROPIC` | Claude | Anthropic models API | Chat | Required |
| `GEMINI` | Gemini | Gemini models API | Chat, text embedding | Required |
| `CLOUDFLARE` | Cloudflare Workers AI | Cloudflare account's Workers AI model search API | Chat, text embedding | Required |
| `OLLAMA` | Ollama (local) | `127.0.0.1:11434/api/tags` on the backend host | Chat, text embedding | Not used |

The Model Studio preset uses the **international** catalog. Its API key must be valid for that
region. The Ollama preset connects to the **backend server's** localhost, not the browser's
computer. A connection may override its provider's default API base URL. A model missing from
a provider's catalog may be entered manually in the assignment
form, but a manual ID is not connection-tested by this API.

### List provider presets

```http
GET /api/admin/model-providers
Authorization: Bearer <adminAccessToken>
```

Status: `200 OK`. The response is an array; one entry looks like:

```json
{
  "provider": "OPENAI",
  "displayName": "OpenAI",
  "requiresApiKey": true,
  "supportedPurposes": ["ANSWER", "CHAT", "ROUTING", "QUERY_REWRITE", "DOCUMENT_SUMMARY", "INFORMATION_EXTRACTION", "TRANSLATION", "EMBEDDING"]
}
```

Use `provider` as the form value and `displayName` as its visible label. `supportedPurposes`
reports known chat and text embedding protocol support. Do not hide other values returned by
`GET /api/admin/model-usage-types` just because they are absent from `supportedPurposes`; their
provider and individual model support is unverified.

### List usage types for the add-model form

```http
GET /api/admin/model-usage-types
Authorization: Bearer <adminAccessToken>
```

Status: `200 OK`. Returns `[{"usageType":"ANSWER","displayName":"Document answers"}, ...]`.
Use `usageType` as the selection value and `displayName` as its label. The available values are
`ANSWER`, `CHAT`, `ROUTING`, `QUERY_REWRITE`, `DOCUMENT_SUMMARY`, `INFORMATION_EXTRACTION`,
`TRANSLATION`, `EMBEDDING`, `MULTIMODAL_EMBEDDING`, `RERANK`, `VISION`, `OCR`,
`SPEECH_TO_TEXT`, `TEXT_TO_SPEECH`, `IMAGE_GENERATION`, and `VIDEO_GENERATION`.
Only one usage type is selected when saving a model. A type in this list is a configuration
option; it does not mean its runtime workflow is implemented or that the selected model supports
it.

```shell
curl http://localhost:8080/api/admin/model-usage-types \
  -H 'Authorization: Bearer session-token'
```

### List, create, and edit connections

```http
GET /api/admin/model-connections
Authorization: Bearer <adminAccessToken>
```

Status: `200 OK`. Returns an array; when no connections exist it returns `[]`.

```json
[
  {
    "connectionId": "3e246d55-2b69-4e13-88bb-8e31dd479e7d",
    "name": "Main OpenAI account",
    "provider": "OPENAI",
    "accountId": "organization-or-account-id",
    "apiBaseUrl": "https://api.openai.com/v1",
    "enabled": true,
    "hasApiKey": true,
    "apiKey": "provider-secret-key",
    "createdAt": "2026-11-02T08:00:00Z",
    "updatedAt": "2026-11-02T08:00:00Z"
  }
]
```

Create a connection:

```http
POST /api/admin/model-connections
Authorization: Bearer <adminAccessToken>
Content-Type: application/json

{
  "name": "Main OpenAI account",
  "provider": "OPENAI",
  "accountId": "organization-or-account-id",
  "apiBaseUrl": "https://api.openai.com/v1",
  "apiKey": "provider-secret-key",
  "enabled": true
}
```

Status: `201 Created`; response is one connection object in the same shape as the list.
The request fields are:

| Field | Required on create | Frontend meaning |
| --- | --- | --- |
| `name` | Yes | Connection name; 1–100 characters after trimming. |
| `provider` | Yes | One of the codes from `GET /api/admin/model-providers`; use `CLOUDFLARE` for Workers AI. |
| `apiKey` | Yes, except `OLLAMA` | Provider API key or Cloudflare Workers AI API token. The list, create, and update responses return this value for the edit form. |
| `accountId` | For `CLOUDFLARE` | Cloudflare Account ID. For other providers, optional metadata; maximum 200 characters. |
| `apiBaseUrl` | No | Optional HTTP(S) base URL; maximum 500 characters. Cloudflare's official URL is derived from `accountId` if omitted. |
| `usageType` | For `CLOUDFLARE` | One code from `GET /api/admin/model-usage-types`, such as `ANSWER` or `EMBEDDING`. |
| `modelId` | For `CLOUDFLARE` | Exact active model identifier, such as `@cf/meta/llama-3.1-8b-instruct-fast`; 1–200 characters after trimming. |
| `enabled` | No | Defaults to `true`; must be enabled when saving a model ID in the same request. |

For other providers, `usageType` and `modelId` may also be sent together when creating a
connection. Either send both or omit both. A selected usage must be supported by that provider.
`accountId` is optional provider account metadata outside Cloudflare;
it is stored and returned but is not sent automatically as a provider authentication header.
`apiBaseUrl` is an optional HTTP(S) base URL (maximum 500 characters), without credentials,
query, or fragment. Omit it to use the provider preset. The URL is stored and returned; the
backend also uses it for model-list requests. For OpenAI-compatible APIs, enter the base URL
ending at `/v1`, not the full `/models` URL. Other providers should use the base path preceding
their models endpoint; for Ollama, enter the server root such as `http://127.0.0.1:11434`.
For `CLOUDFLARE`, `accountId`, `usageType`, and `modelId` are required when creating a connection.
Enter a Cloudflare Workers AI API token as `apiKey`;
the model list comes from the account's Workers AI model search API. If `apiBaseUrl` is omitted,
the backend resolves the model for future calls with
`https://api.cloudflare.com/client/v4/accounts/{accountId}/ai/v1`. A custom `apiBaseUrl` is
stored for future inference calls, while catalog discovery still uses Cloudflare's official
account endpoint. Use an active chat-capable model ID such as
`@cf/meta/llama-3.1-8b-instruct-fast` for chat or an appropriate `@cf/...` embedding model.
The older `@cf/meta/llama-3.1-8b-instruct` example was deprecated; do not copy it into a new
connection. Model availability can change, so verify the selected ID in Cloudflare's current
model catalog. The account ID can contain letters, digits, `_`, and `-`.
See [Cloudflare's OpenAI-compatible API](https://developers.cloudflare.com/workers-ai/configuration/open-ai-compatibility/),
[model search API](https://developers.cloudflare.com/api/resources/ai/subresources/models/methods/list/),
and [model deprecation changelog](https://developers.cloudflare.com/changelog/product/workers-ai/).
Do not persist the form's `apiKey` in browser storage.

For the **Add Cloudflare model** form, show input fields for Account ID, API token, usage type,
and model ID. Make all four required before enabling Save. The model ID can be typed directly;
it need not appear in the live model list. If the selected usage already has a model, show the
existing model ID and explain that saving will replace it.
For example, to add a document-answering model in one request:

```http
POST /api/admin/model-connections
Authorization: Bearer <adminAccessToken>
Content-Type: application/json

{
  "name": "Cloudflare Workers AI",
  "provider": "CLOUDFLARE",
  "accountId": "your-cloudflare-account-id",
  "apiKey": "your-workers-ai-api-token",
  "usageType": "ANSWER",
  "modelId": "@cf/meta/llama-3.1-8b-instruct-fast"
}
```

Status: `201 Created`. The response is the connection object above, including `apiKey`.
The selected model ID is stored in `rag_model_assignments.model_id` under `usage_type=ANSWER`;
the connection response does not contain `modelId` or `usageType`. Call
`GET /api/admin/model-assignments` to display it after creation. If the type already has
another model, this request replaces that type's assignment. Creation and assignment are one
database transaction. Missing Account ID, usage type, model ID, or API token returns `400`.
For an existing Cloudflare connection, use `PUT /api/admin/model-assignments/{usageType}` to
change its model ID; the connection update endpoint edits connection settings only.

```shell
curl -X POST http://localhost:8080/api/admin/model-connections \
  -H 'Authorization: Bearer session-token' -H 'Content-Type: application/json' \
  -d '{"name":"Cloudflare Workers AI","provider":"CLOUDFLARE","accountId":"your-cloudflare-account-id","apiKey":"your-workers-ai-api-token","usageType":"ANSWER","modelId":"@cf/meta/llama-3.1-8b-instruct-fast"}'
```

When Edit is opened, use the selected row from `GET /api/admin/model-connections` to prefill
the form. `apiKey` is returned as the saved plaintext value; render it in a password input
(`type="password"`) so it is masked on the page. For a connection without a key, `apiKey` is
`null`. If a stored key cannot be decrypted, the list request returns `503` with an `error`.
Do not put the key in browser storage, URLs, analytics, or console logs.

Edit an existing connection using `PUT /api/admin/model-connections/{id}` with the connection
fields from the JSON example; `usageType` and `modelId` are only used on creation. Status:
`200 OK`; the response is the updated connection object including `apiKey`. Send `apiKey: null`
or omit it to retain the stored key. Send a new key to replace it. If `enabled` is omitted on
update, its previous value is retained. The `provider` must remain the original provider;
create a new connection to switch providers. Omitting `accountId` or `apiBaseUrl` on update
retains the stored value; send an empty string to clear either field. Set `enabled: false` to
disable a connection.

```shell
curl -X PUT http://localhost:8080/api/admin/model-connections/3e246d55-2b69-4e13-88bb-8e31dd479e7d \
  -H 'Authorization: Bearer session-token' -H 'Content-Type: application/json' \
  -d '{"name":"Main OpenAI account","provider":"OPENAI","enabled":false}'
```

### Delete a model connection

```http
DELETE /api/admin/model-connections/{id}
Authorization: Bearer <adminAccessToken>
```

`id` is the `connectionId` from `GET /api/admin/model-connections`. The request has no body.
Status: `204 No Content`, with an empty body. The connection and its encrypted API key are
removed from MySQL only when no usage assignment references it. If any purposes are still
assigned, the server returns `409 Conflict` with an `error` naming the purposes and telling the
caller to unassign or reassign them first. Other connections and assignments are unchanged.

```json
{"error":"This model connection is still assigned to ANSWER, ROUTING. Unassign or reassign these purposes before deleting the connection."}
```
This deletes **our saved connection only**; it does not revoke the provider API key at the
provider or delete any remote model.

On the AI configuration page, display Delete beside each saved connection. Before calling it,
find matching entries in `GET /api/admin/model-assignments`. If any are bound, prompt the user
to unassign or reassign those purposes before deleting. Disable the row's actions during the
request. After `204`, remove the row and clear the selected connection and model dropdown.
If the request fails, keep the row and selections unchanged and display the API `error`.

| Status | Condition | Frontend behavior |
| --- | --- | --- |
| `401` | No valid login session. | Return to login. |
| `403` | Logged-in user is not an administrator. | Hide Model Settings or show access denied. |
| `404` | The connection was already removed. | Refresh connections and assignments. |
| `409` | One or more purposes remain assigned. | Display the API error and guide the user to unassign or reassign them. |
| `503` | MySQL could not complete deletion. | Keep the row and offer retry. |

```javascript
const response = await fetch(`/api/admin/model-connections/${encodeURIComponent(connectionId)}`, {
  method: "DELETE",
  headers: { Authorization: `Bearer ${accessToken}` },
});
if (response.status === 204) {
  // Refetch connections and purpose assignments; clear the selected model dropdown.
} else {
  const { error } = await response.json();
  // Keep the row visible and display error.
}
```

```shell
curl -X DELETE http://localhost:8080/api/admin/model-connections/3e246d55-2b69-4e13-88bb-8e31dd479e7d \
  -H 'Authorization: Bearer session-token'
```

### Refresh models and test catalog access

```http
GET /api/admin/model-connections/{id}/models
Authorization: Bearer <adminAccessToken>
```

Status: `200 OK`. Returns a dynamically fetched array such as:

```json
[
  {"modelId": "provider-model-id", "displayName": "Provider Model Name"}
]
```

Use `modelId` as the value saved in a purpose assignment, and `displayName` as the dropdown
label. An empty array means the catalog returned no models. Call this when a connection is
selected and when the user clicks “Refresh models”; do not call it on every page render.
For most providers the request uses the connection's `apiBaseUrl` when configured, otherwise
the preset URL. Cloudflare model discovery always uses its Account ID and official account
model search endpoint.

```http
POST /api/admin/model-connections/{id}/test
Authorization: Bearer <adminAccessToken>
```

Status: `200 OK` when the catalog can be read:

```json
{"status":"UP","discoveredModelCount":12}
```

This test checks API key and catalog reachability, not whether a specific model can generate
answers or embeddings. The frontend should show that distinction beside the test result.

```shell
curl http://localhost:8080/api/admin/model-connections/3e246d55-2b69-4e13-88bb-8e31dd479e7d/models \
  -H 'Authorization: Bearer session-token'

curl -X POST http://localhost:8080/api/admin/model-connections/3e246d55-2b69-4e13-88bb-8e31dd479e7d/test \
  -H 'Authorization: Bearer session-token'
```

### Read and change purpose assignments

```http
GET /api/admin/model-assignments
Authorization: Bearer <adminAccessToken>
```

Status: `200 OK`. Returns one item for every code in `GET /api/admin/model-usage-types`.
With no configuration, all items have null selection fields. A sample of the response is:

```json
[
  {"purpose":"ANSWER","connectionId":null,"modelId":null,"updatedAt":null},
  {"purpose":"EMBEDDING","connectionId":null,"modelId":null,"updatedAt":null},
  {"purpose":"ROUTING","connectionId":null,"modelId":null,"updatedAt":null}
]
```

The real response includes the remaining usage types as well. `purpose` here is the same code
named `usageType` in the dropdown response. Each code appears once, so the page can display one
model per type. A row with `connectionId: null` and `modelId: null` means “Not configured.”

In the add-model form, bind the selected model to the selected usage type. Replace `ANSWER` in
the path with the chosen `usageType`:

```http
PUT /api/admin/model-assignments/ANSWER
Authorization: Bearer <adminAccessToken>
Content-Type: application/json

{"connectionId":"3e246d55-2b69-4e13-88bb-8e31dd479e7d","modelId":"provider-model-id"}
```

Status: `200 OK`; returns the saved assignment, for example
`{"purpose":"ANSWER","connectionId":"3e246d55-2b69-4e13-88bb-8e31dd479e7d","modelId":"provider-model-id","updatedAt":"2026-11-04T08:00:00Z"}`.
The database stores the selected code in `rag_model_assignments.usage_type`. That column is the
primary key, so saving the same type again replaces its previous model. The frontend should show
the current assignment before replacing it, then refresh `GET /api/admin/model-assignments`.
For a conversation model, select `ANSWER` (document answers) or `CHAT` (general chat) and put
the provider's **conversation model ID** in `modelId`. This value is already persisted in
`rag_model_assignments.model_id`; it is not duplicated on the connection record.

To remove the selected model for one type, send `{"connectionId":null,"modelId":null}` to the
same path and refresh the list. This clears the selection for that usage type; it does not delete
the provider connection or remote model. Both fields must be set or both null. `modelId` is trimmed and
limited to 200 characters. A connection must exist and be enabled. Known chat and text embedding
provider restrictions are checked; other type and individual model support is not verified with
an inference request. Show manual model IDs as unverified.

For example, the frontend can send the selected usage and model like this:

```javascript
const response = await fetch(
  `/api/admin/model-assignments/${encodeURIComponent(usageType)}`,
  {
    method: "PUT",
    headers: {
      Authorization: `Bearer ${accessToken}`,
      "Content-Type": "application/json",
    },
    body: JSON.stringify({ connectionId, modelId }),
  },
);
if (!response.ok) {
  const { error } = await response.json();
  throw new Error(error);
}
// Refetch GET /api/admin/model-assignments to update the page.
```

For a Remove action, send the same request with both `connectionId` and `modelId` set to `null`.

```shell
curl http://localhost:8080/api/admin/model-connections \
  -H 'Authorization: Bearer session-token'

curl http://localhost:8080/api/admin/model-assignments \
  -H 'Authorization: Bearer session-token'
```

### Frontend errors and examples

| Status | Situation | Page behavior |
| --- | --- | --- |
| `400` | Invalid name, missing key, incomplete assignment, wrong purpose/provider combination, or provider change. | Keep form values and show `error` beside the relevant form. |
| `401` | Login session missing or expired. | Return to login. |
| `403` | Logged-in user is not `ADMIN`. | Hide Model Settings and show an access-denied state if opened directly. |
| `404` | A connection ID no longer exists. | Refresh the connection list and clear the selection. |
| `502` | The provider model catalog could not be loaded or tested. | Show a retry action; allow manual model ID input when appropriate. |
| `503` | The server encryption key is absent, cannot decrypt a stored credential, or MySQL could not delete a connection. | Show the returned error; keep the row on delete failure. |

All errors use `{"error":"..."}`. Example calls:

```shell
curl http://localhost:8080/api/admin/model-providers \
  -H 'Authorization: Bearer session-token'

curl -X POST http://localhost:8080/api/admin/model-connections \
  -H 'Authorization: Bearer session-token' -H 'Content-Type: application/json' \
  -d '{"name":"Main OpenAI account","provider":"OPENAI","apiKey":"provider-secret-key"}'

curl -X PUT http://localhost:8080/api/admin/model-assignments/ANSWER \
  -H 'Authorization: Bearer session-token' -H 'Content-Type: application/json' \
  -d '{"connectionId":"3e246d55-2b69-4e13-88bb-8e31dd479e7d","modelId":"provider-model-id"}'
```

## Chat and Document Answer API

Document retrieval now starts two independent paths when the existing routing decision calls for
knowledge-base search and the authenticated user has at least one document with a current
ingestion. The document path retains Profile/Metadata candidate selection and per-document
keyword/vector Chunk search. The global path searches Chunks directly across the request's
authorized document IDs and their exact current ingestion IDs, using both keyword and configured
vector search. Global results can contribute evidence even when no Profile is selected. Both paths
reuse one request-scoped query embedding for the same retrieval text and model. With no embedding
assignment, both keyword paths still run. The same behavior applies to `/api/chat/ask`,
`/api/chat/ask/stream`, and `/api/search/test`; the latter still omits answer generation and can
skip evidence assessment by request. `GET /api/search` is unchanged.

The global search reads at most `min(10, 2 * topK)` results per channel. Fusion uses each Chunk's
best rank for keyword and best rank for vector across scoped and global searches, then sums
`1 / (60 + keywordRank)` and `1 / (60 + vectorRank)` for available signals. Repeated hits from the
same method contribute once. Identity is `(documentId, ingestionId, chunkIndex)`; score ties use
that identity in ascending order. At most `2 * topK` fused Chunks enter evidence assessment.
The existing evidence acceptance and no-evidence rules still apply. A single selected document
whose scope and version exactly match the global query reuses the global result when both channels
complete successfully.

Vector answer filtering and the optional low-score recovery are configured on the backend. The
normal threshold remains `0.8`; recovery is disabled by default. When enabled, the recovery threshold
defaults to `0.75` and its configured maximum is three candidates. These values apply to the raw ES
hit `_score` already used by the answer-time vector filter; the application does not convert that
score. The recovery interval is inclusive at the lower boundary and exclusive at the normal
threshold: `fallback.min-score <= rawScore < min-score`.

```yaml
rag:
  retrieval:
    vector:
      min-score: 0.8
      fallback:
        enabled: false
        min-score: 0.75
        top-k: 3
```

Set `rag.retrieval.vector.fallback.enabled: true` in `application.yml` to enable the experimental
recovery. Set it back to `false` to restore the default behavior. Restart the backend after changing
the configuration. Thresholds must be finite values in `[0.0, 1.0]`, the
fallback threshold cannot exceed the normal threshold, and `top-k` must be between 1 and 10. The
effective recovery cap is also limited by the existing fused-candidate limit (`2 * topK`). Recovery
is considered only in `DIRECT`, when document evidence retrieval is required, normal fusion is empty,
all keyword channels completed without hits, query embedding succeeded, at least one vector channel
completed, no normal-threshold vector hit exists, and at least one source-valid raw vector hit is in
the recovery interval. It does not run for failed/skipped vector retrieval, empty authorization scope,
keyword hits, existing normal candidates, or `REVIEWED` mode. It reuses current-request results and
does not issue another ES, embedding, or evidence-review model call.

Trace steps include `global_retrieval_started`, `global_keyword`, `global_vector`,
`query_embedding`, `retrieval_fusion`, `retrieval_summary`, and `scoped_retrieval` when identical
work is reused. Retrieval channel steps report execution status, ES call count, request size,
returned count, `totalHits` with its ES relation where available, actual task duration, vector `k`
and `numCandidates`, scope/version, and a bounded list of hit identities and raw ES scores.
`retrieval_fusion` includes bounded candidate-level channel ranks, raw scores, RRF contributions,
fused score, final rank, threshold statistics, and a diagnostic keyword-only ranking comparison.
That comparison reuses this request's candidates and does not change production ranking or issue
additional requests. It is not a separate full keyword-search experiment.

#### Retrieval observability event contract

The event maps below describe the actual backend structure. In a live stream, each map is the `data`
of an SSE event named `status`. In a persisted execution trace, the same map is one element of
`steps[]`. The event name is the value of `step`; retrieval statistics are **root-level siblings** of
`step`, `requestId`, and timing fields. They are not nested under an API property named
`evidenceDetails`. `evidenceDetails={...}` is only the backend log formatter's label for selected
event fields.

`global_keyword` and `global_vector` are emitted when Chunk retrieval is requested. With an authorized
current-version scope, they search that whole scope independently of the Profile or Metadata-selected
documents. If no global retrieval session can be started, abbreviated skipped channel events report
`status: NOT_EXECUTED` and a reason. `scoped_keyword` and `scoped_vector` are emitted for each
selected document/version retrieval; if identical global results are reused, a separate
`scoped_retrieval` event reports `REUSED_GLOBAL`. An executed query returning no hits is
`status: COMPLETED` with `count: 0`.

`global_keyword` and `global_vector` use the channel fields below. The scoped channel events use the
same schema, but normally have `documentId` and `documentVersion` instead of a populated
`authorizedDocumentVersions` map, and do not include the global `hits` array. When no metric object
exists, the abbreviated skipped event contains `step`, `channel`, `status`, `esCalled`,
`esRequestCount`, `count`, `reason`, and `degraded`; fields requiring a concrete query or scope are
omitted.

| Field | JSON type | Nullable / omission | Meaning and unit |
| --- | --- | --- | --- |
| `step`, `channel` | string | Required | Event/channel name: `global_keyword`, `global_vector`, `scoped_keyword`, or `scoped_vector`. |
| `requestId` | string | Required after Trace enrichment | ID shared by all events in one request. |
| `scope` | string | Required when a metric exists | `AUTHORIZED_GLOBAL_SCOPE` for global search; `DOCUMENT_SCOPE` for a per-document search. |
| `documentId`, `documentVersion` | string | Omitted when null | Scoped document and its current `ingestionId` version. |
| `authorizedDocumentVersions` | object of string to string | Omitted when empty | Bounded map of authorized `documentId` to current `ingestionId`; at most 50 entries. |
| `authorizedScopeCount` | integer | Required when a metric exists | Number of document/version pairs in the scope before the map display bound. |
| `authorizedScopeTruncated` | boolean | Required when a metric exists | Whether more than 50 scope pairs were omitted from the map. |
| `status` | string | Required | `COMPLETED`, `FAILED`, or `NOT_EXECUTED`. |
| `esCalled` | boolean | Required when a metric exists | Whether this channel issued an ES request. |
| `esRequestCount` | integer | Required | ES requests made by this channel metric; normally 1, or 0 when skipped. |
| `requestSize`, `count`, `deduplicatedCount` | integer | Required | Requested page size; ES hits returned after source mapping; distinct stable Chunk identities among those hits. |
| `totalHits` | integer | Omitted if unavailable/unknown | ES response's total hit value when supplied with a known relation. For kNN, do not interpret this as a count of every corpus item matching a semantic concept. |
| `totalHitsRelation` | string | Omitted if unavailable | ES relation, typically `Eq` or `Gte`; `UNKNOWN` is represented by omitting both total fields. |
| `durationMs` | integer | Omitted when not measured | Time spent by this channel task, in milliseconds. |
| `k`, `numCandidates` | integer | Vector channel only; omitted otherwise | Actual vector query parameters. `numCandidates` is bounded by the implementation and may be greater than `requestSize`. |
| `reason` | string | Omitted when null | Failure or skip reason, for example `NOT_CONFIGURED`, `QUERY_EMBEDDING_FAILED`, or `NO_SELECTED_SCOPE_DOCUMENTS`. Failure metrics use the exception class, not the full exception text. |
| `degraded` | boolean | Required when a metric exists | Channel degradation marker. A completed zero-hit request is not itself a failure. |
| `hits` | array of objects | Successful global channel event only | Up to 50 returned hits, in this channel's rank order. Each has `documentId` (string), `ingestionId` (string), `chunkIndex` (integer), `rank` (integer, one-based), and `rawScore` (number). |
| `hitDetailsTruncated` | boolean | Successful global channel event only | True when more than 50 hit identities were returned and only the first 50 are shown. |
| `elapsedMs`, `eventIntervalMs` | integer | Required after Trace enrichment | Request elapsed time and interval since the preceding emitted Trace event, in milliseconds. |

For `query_embedding`, the event is emitted after the request's shared embedding result is observed.
Global and scoped vector searches reuse that request-scoped result for the same retrieval query and
embedding model; `embeddingCallCount` is the number of actual embedding calls, not the number of
searches or consumers waiting for the shared result.

| Field | JSON type | Nullable / omission | Meaning and unit |
| --- | --- | --- | --- |
| `step` | string | Required | `query_embedding`. |
| `requestId` | string | Required after Trace enrichment | Request identifier. |
| `status` | string | Required | `SUCCESS`, `FAILED`, `NOT_CONFIGURED`, or `PENDING` while the shared vector future is still running. The event is normally emitted after retrieval futures have been joined. |
| `modelId`, `provider` | string | Omitted when unavailable | Embedding model and provider identifiers; never includes credentials. |
| `vectorDimensions` | integer | Omitted when unavailable | Number of dimensions in the generated query vector. The vector itself is never returned. |
| `durationMs`, `queueWaitMs` | integer | Omitted when not measured | Embedding task execution time and time queued before execution, in milliseconds. `durationMs` is not the total wait time of all retrieval consumers. |
| `embeddingCallCount` | integer | Required | Actual embedding calls made in this request session. |
| `sharedRequestResult`, `reusedAcrossScopes`, `degraded` | boolean | Required when emitted | Whether the result belongs to the shared request retrieval session; whether selected document scopes reused it; whether embedding was unavailable or failed. |
| `reason` | string | Omitted when no failure/skip reason | Safe failure category or `NOT_CONFIGURED`; raw inputs and credentials are excluded. |
| `elapsedMs`, `eventIntervalMs` | integer | Required after Trace enrichment | Request elapsed and event interval, in milliseconds. |

The `retrieval_fusion` event has root-level fields plus a `diagnostics` object. Candidate references
use `documentId:ingestionId:chunkIndex`; the document version component is the `ingestionId`.
Ranks are one-based. Missing channel ranks and channel scores are JSON `null`, not rank zero.

| Root / diagnostic field | JSON type | Nullable / omission | Meaning |
| --- | --- | --- | --- |
| `step`, `requestId` | string | Required | `retrieval_fusion` and request identifier. |
| `beforeCount`, `afterCount`, `duplicatesRemoved`, `evidenceCandidateCount`, `globalOutsideSelectedCount` | integer | Required | `beforeCount` is the sum of scoped ranking hit rows and global hit rows; `afterCount` is the limited fused output size; `duplicatesRemoved` is exactly `beforeCount - afterCount` (therefore it also includes rows excluded by the final limit and is not a pure duplicate count); `evidenceCandidateCount` is the fused output size; `globalOutsideSelectedCount` counts output candidates outside the summary-selected document IDs. |
| `diagnostics.rrfConstant`, `keywordWeight`, `vectorWeight`, `finalLimit` | number / integer | Required | RRF constant 60; current modality weights (both 1.0); maximum selected result count passed to fusion (currently `2 * topK`). |
| `globalKeywordCount`, `globalVectorRawCount`, `scopedKeywordCount`, `scopedVectorRawCount` | integer | Required | Raw hit counts from each global channel and the scoped channel lists, before cross-scope identity deduplication. |
| `keywordEffectiveCount`, `vectorEffectiveCount`, `keywordOnlyCount`, `vectorOnlyCount`, `bothCount` | integer | Required | Distinct stable Chunk identities with an effective signal for that modality; modality-exclusive and intersection counts. Vector effective candidates have passed the answer threshold. |
| `fusedCandidateCount`, `selectedCount`, `selectedKeywordOnlyCount`, `selectedVectorOnlyCount`, `selectedBothCount` | integer | Required | Unique fused identities before limit; selected count; signal-source categories among selected results. |
| `keywordBaselineTopK`, `keywordBaselineScope`, `mixedTopK`, `topKIntersection`, `mixedAddedCount`, `keywordRemovedCount`, `topKRankChangedCount`, `vectorChangedTopK` | integer / string / boolean | Required | Diagnostic comparison of the keyword-only ranking over this request's already retrieved candidate set against the mixed result. It is not a separate full keyword search. `vectorChangedTopK` is true for a membership or ordering change. |
| `vectorThreshold`, `vectorThresholdScoreType`, `vectorThresholdStage`, `vectorScoreConversion` | number / string | Required | Current threshold (0.8); raw ES hit score is the tested value; filtering occurs before RRF input; no application-layer score conversion is applied. |
| `vectorRawCountBeforeThreshold`, `vectorUniqueCountBeforeThreshold`, `vectorUniqueCountAfterThreshold`, `vectorUniqueThresholdFilteredCount`, `vectorThresholdFilteredCount` | integer | Required | `vectorRawCountBeforeThreshold` counts score values in the stable-identity keyed raw-score map (not every duplicate hit occurrence); `vectorUniqueCountBeforeThreshold` counts distinct raw vector identities; `vectorUniqueCountAfterThreshold` counts distinct identities included in fusion; `vectorUniqueThresholdFilteredCount` counts distinct identities removed; `vectorThresholdFilteredCount` counts rejected hit occurrences across scoped and global raw vector lists. |
| `vectorRawScoreStats`, `vectorEffectiveScoreStats` | object | Required | `count` (integer), and when non-empty `min`, `max`, `average` (numbers) for unique raw vector scores before filtering and unique effective vector scores after filtering. |
| `candidateDetails` | array of objects | Required, bounded | Candidate-level ranks, scores and final selection; at most 100 rows. See candidate field table below. |
| `candidateDetailsTruncated` | boolean | Required | True if more than 100 fused candidates existed and the candidate detail array was capped. |
| `durationMs`, `elapsedMs`, `eventIntervalMs` | integer | `durationMs` is producer supplied | Fusion task time, request elapsed time, and event interval, all in milliseconds. |

Each `candidateDetails[]` object has `documentId` (string), `ingestionId` (string), `chunkIndex`
(integer), `fileName` (string or null), `globalKeywordRank`, `globalVectorRank`, `scopedKeywordRank`,
`scopedVectorRank`, `effectiveKeywordRank`, and `effectiveVectorRank` (integer or null),
`keywordRawScore` and `vectorRawScore` (number or null), `vectorSimilarity` (currently null because
the application does not calculate a separate converted similarity), `keywordRrfContribution`,
`vectorRrfContribution`, and `rrfScore` (numbers), `finalRank` (one-based integer), and `selected`
(boolean). Raw scores and RRF scores are unitless. Effective ranks use the best (lowest) rank across global and scoped results for the same
signal; duplicate global/scoped hits for one signal do not add that signal's RRF contribution twice.
The score is `keywordWeight / (60 + effectiveKeywordRank) + vectorWeight / (60 + effectiveVectorRank)`
for available signals. Equal RRF scores are ordered by the stable identity
`documentId:ingestionId:chunkIndex` ascending.

`retrieval_summary` reports the request-level result, not a new ES query. `retrievalMode` is
`HYBRID`, `KEYWORD_ONLY`, `VECTOR_ONLY`, or `NO_RESULT`. The execution flags describe whether the
corresponding channel completed; candidate counts describe returned/effective hits. Thus a vector
query can have executed successfully with zero effective candidates, which differs from embedding
failure or a skipped vector channel.

| Field | JSON type | Nullable / omission | Meaning and unit |
| --- | --- | --- | --- |
| `step`, `requestId` | string | Required | `retrieval_summary` and request identifier. |
| `retrievalMode` | string | Required | `HYBRID`, `KEYWORD_ONLY`, `VECTOR_ONLY`, or `NO_RESULT`. |
| `degraded` | boolean | Required | True when embedding is unavailable/failed or a channel failed. |
| `degradationReasons` | array of strings | Required | Safe reason codes for embedding or channel degradation. |
| `embeddingStatus`, `embeddingFailureType` | string | Failure type omitted when absent | Embedding state and safe exception category. |
| `embeddingCallCount`, `esRequestCount` | integer | Required | Actual embedding calls and summed channel ES request counts. |
| `keywordCandidateCount`, `vectorCandidateCount`, `keywordEffectiveCandidateCount`, `vectorEffectiveCandidateCount`, `fusedCandidateCount` | integer | Required | Raw channel result totals, distinct effective modality candidates, and final fused result count. |
| `vectorChangedTopK` | boolean | Required | Whether the diagnostic comparison found a membership or rank change. |
| `fusionDiagnostics` | object | Required | Same diagnostics object documented for `retrieval_fusion`. |
| `retrievalDurationMs` | integer | Required | Elapsed retrieval-session time in milliseconds; includes waiting for parallel retrieval tasks, not the sum of all task durations. |
| `globalKeywordExecuted`, `globalVectorExecuted` | boolean | Required | Whether that global channel issued an ES request (`esRequestCount > 0`); an attempted request may still have failed. |
| `keywordQueryExecuted`, `vectorQueryExecuted` | boolean | Required | Whether any channel of that modality reached `COMPLETED`; a completed channel can return zero hits. |
| `elapsedMs`, `eventIntervalMs` | integer | Required after Trace enrichment | Request elapsed and event interval, in milliseconds. |

The remaining retrieval-related events have these actual shapes:

* `evidence_candidate_snapshot` is emitted after fusion. Root fields: `step` (string), `mode`
  (`DIRECT` or `REVIEWED`, string), `candidateCount` (integer), `fingerprint` (SHA-256 hex string
  of the ordered stable references), `candidates` (array), and Trace timing fields. Each candidate
  has `rank` (one-based integer), `reference` (string), `documentId` (string), `ingestionId`
  (string), `chunkIndex` (zero-based integer), and `score` (unitless number; the hit score retained
  by the candidate, not the RRF score), and `retrievalStatus` (`NORMAL` or `VECTOR_FALLBACK`). These root and candidate fields are non-null; `candidates`
  may be empty. `rank` is a retrieval ordinal, not a citation. This snapshot is not the final
  citation list.
* `answer_context_sources` is emitted in `DIRECT` mode. Root fields: `step`, `requestId`, `mode`,
  `candidateCount`, `sourceCount` (integers), `sources` (array), `excluded` (array), `fingerprint`
  (string), and Trace timing fields. These root fields are non-null; the arrays can be empty. A source contains `citation` and `retrievalRank` (one-based
  integers), `reference`, `documentId`, and `ingestionId` (strings), `chunkIndex`,
  `originalLength`, and `inputLength` (integers measured in Java String UTF-16 code units),
  `truncated` (boolean), and `ranges` (array of source-range strings using start-inclusive,
  end-exclusive Java String offsets), and `retrievalStatus` (`NORMAL` or `VECTOR_FALLBACK`). An excluded entry contains `reference` (string), `rank`
  (integer), and `reason` (string): `NO_TEXT_WITHIN_CONTEXT_BUDGET`,
  `CONFIRMED_REQUESTED_IDENTIFIER_CONFLICT`, `CONFIRMED_REQUESTED_SUBJECT_CONFLICT`, or
  `DUPLICATE_SOURCE`. All listed source/excluded fields are non-null; arrays may be empty. The source
  content itself is not included in this diagnostic event. These are
  authorized original passages supplied as unreviewed candidates in DIRECT mode; they are not
  evidence-model-confirmed passages.
* `answer_citation_mapping` is emitted after answer generation. Root fields: `step`, `requestId`,
  `mode` (`DIRECT` or `REVIEWED`), `providedSourceCount`, `citedSourceCount` (integers),
  `providedReferences` (array of stable-reference strings), `citedSources` (array),
  `invalidCitationNumbers` (array of strings), and Trace timing fields. Root fields are non-null;
  arrays can be empty. Each cited source contains
  `citation` (one-based integer), `reference`, `documentId`, and `ingestionId` (strings), and
  `chunkIndex` (integer), and `retrievalStatus` (`NORMAL` or `VECTOR_FALLBACK`). Citation numbers index the final `sources` list; they are not Chunk indices.
  Listed scalar fields are non-null; citation/reference arrays can be empty.

`vector_fallback` reports why the bounded recovery did or did not run. The same event map is included
as `retrieval_summary.vectorFallback`; the standalone event is also emitted in the SSE stream and
persisted `steps[]`. The original `retrieval_fusion.afterCount` and
`retrieval_summary.fusedCandidateCount` remain the normal RRF counts and are never overwritten by
recovered candidates. Recovered passages are separate, unreviewed candidates; they do not receive
keyword ranks, RRF contributions, or a synthetic fusion score.

| Field | JSON type | Nullable / omission | Meaning |
| --- | --- | --- | --- |
| `step` | string | Required | `vector_fallback`. |
| `enabled`, `eligible`, `triggered` | boolean | Required | Configured toggle; whether a recovery candidate survived all source checks; whether at least one candidate was actually recovered. |
| `reason` | string | Required | Outcome/reason code listed below. |
| `normalThreshold`, `fallbackThreshold` | number | Required | Normal and recovery boundaries, applied to raw ES vector `_score`. |
| `fallbackTopK` | integer | Required | Configured recovery cap. Runtime selection is additionally bounded by the existing fused-candidate limit (`2 * topK`). |
| `normalCandidateCount`, `rawVectorCandidateCount`, `uniqueVectorCandidateCount`, `eligibleFallbackCandidateCount`, `recoveredCandidateCount`, `rejectedCandidateCount`, `sourceRejectedCandidateCount` | integer | Required | Normal fusion size; raw vector hit occurrences from completed channels; unique stable vector identities; identities in the score interval; recovered passages; unique vector identities not recovered; candidates excluded by existing DIRECT source checks. |
| `selectedReferences` | array of strings | Required; may be empty | Stable references `documentId:ingestionId:chunkIndex` in final recovered order. |
| `candidates` | array of objects | Required; empty if no completed vector hits | At most 50 candidate diagnostics, sorted by raw vector score descending then stable reference. |
| `candidateDetailsTruncated` | boolean | Required | True when unique raw vector candidates exceed the 50-row diagnostic bound. |

Each `candidates[]` entry contains `reference` (string), `fileName` (string, omitted if null),
`documentId` (string), `ingestionId` (string), `chunkIndex` (integer), `rawVectorScore` (number),
`rawVectorRank` (integer, rank from the channel that supplied the retained highest score),
`channelRanks` (object of channel name to one-based rank), `meetsFallbackThreshold` (boolean),
`recovered` (boolean), and `filterReason` (string, omitted when recovered and no rejection applies).
Channel names are `global_vector` and `scoped_vector`. Reasons currently include `DISABLED`,
`MODE_NOT_DIRECT`, `DOCUMENT_RETRIEVAL_NOT_REQUIRED`, `EMPTY_AUTHORIZED_SCOPE`,
`NO_AUTHORIZED_CURRENT_VERSION_SCOPE`, `RETRIEVAL_NOT_EXECUTED`, `NORMAL_CANDIDATES_PRESENT`, `KEYWORD_CHANNEL_FAILED`,
`KEYWORD_CHANNEL_NOT_CONFIRMED`, `KEYWORD_CANDIDATES_PRESENT`, `EMBEDDING_NOT_CONFIGURED`,
`QUERY_EMBEDDING_FAILED`, `VECTOR_CHANNEL_FAILED`, `VECTOR_CHANNEL_NOT_EXECUTED`, `NO_VECTOR_RESULTS`,
`NORMAL_VECTOR_CANDIDATE_PRESENT`, `BELOW_FALLBACK_THRESHOLD`, `RECOVERED`, and
`ALL_CANDIDATES_REJECTED_BY_SOURCE_RULES`. Candidate filter reasons include `INVALID_SCORE`,
`AT_OR_ABOVE_NORMAL_THRESHOLD`, `BELOW_FALLBACK_THRESHOLD`, source exclusion reasons documented
under `answer_context_sources`, a request-level gate reason when a score-eligible candidate was not
considered, `SOURCE_LIMIT_OR_DUPLICATE`, and `FALLBACK_TOP_K_LIMIT`.

Successful recovery example (illustrative IDs and scores):

```json
{
  "step": "vector_fallback",
  "requestId": "request-example",
  "enabled": true,
  "eligible": true,
  "triggered": true,
  "reason": "RECOVERED",
  "normalThreshold": 0.8,
  "fallbackThreshold": 0.75,
  "fallbackTopK": 3,
  "normalCandidateCount": 0,
  "rawVectorCandidateCount": 4,
  "uniqueVectorCandidateCount": 4,
  "eligibleFallbackCandidateCount": 3,
  "recoveredCandidateCount": 3,
  "rejectedCandidateCount": 1,
  "sourceRejectedCandidateCount": 0,
  "selectedReferences": ["doc-a:ing-a:1", "doc-b:ing-b:2", "doc-c:ing-c:0"],
  "candidates": [
    {"reference":"doc-a:ing-a:1","fileName":"a.txt","documentId":"doc-a","ingestionId":"ing-a","chunkIndex":1,"rawVectorScore":0.773,"rawVectorRank":1,"channelRanks":{"global_vector":1},"meetsFallbackThreshold":true,"recovered":true},
    {"reference":"doc-b:ing-b:2","fileName":"b.txt","documentId":"doc-b","ingestionId":"ing-b","chunkIndex":2,"rawVectorScore":0.771,"rawVectorRank":2,"channelRanks":{"global_vector":2},"meetsFallbackThreshold":true,"recovered":true},
    {"reference":"doc-c:ing-c:0","fileName":"c.txt","documentId":"doc-c","ingestionId":"ing-c","chunkIndex":0,"rawVectorScore":0.76,"rawVectorRank":3,"channelRanks":{"scoped_vector":2},"meetsFallbackThreshold":true,"recovered":true}
  ],
  "candidateDetailsTruncated": false
}
```

Non-trigger examples use the same shape and report `triggered: false`, an empty
`selectedReferences`, and a reason such as `DISABLED`, `NORMAL_CANDIDATES_PRESENT`,
`KEYWORD_CANDIDATES_PRESENT`, `VECTOR_CHANNEL_FAILED`, or `BELOW_FALLBACK_THRESHOLD`. Candidates
below the fallback threshold remain excluded and follow the ordinary no-evidence behavior. Because
the new event is a root-level status payload, the same JSON is returned in streaming `status` data
and in historical trace `steps[]`; no separate endpoint or frontend switch is required to enable it.

For example, a successful vector query whose unique results all score below the configured recovery
threshold remains in the ordinary no-evidence path:

```json
{
  "step": "vector_fallback",
  "requestId": "request-example",
  "enabled": true,
  "eligible": false,
  "triggered": false,
  "reason": "BELOW_FALLBACK_THRESHOLD",
  "normalThreshold": 0.8,
  "fallbackThreshold": 0.75,
  "fallbackTopK": 3,
  "normalCandidateCount": 0,
  "rawVectorCandidateCount": 2,
  "uniqueVectorCandidateCount": 2,
  "eligibleFallbackCandidateCount": 0,
  "recoveredCandidateCount": 0,
  "rejectedCandidateCount": 2,
  "sourceRejectedCandidateCount": 0,
  "selectedReferences": [],
  "candidates": [
    {"reference":"doc-a:ing-a:0","documentId":"doc-a","ingestionId":"ing-a","chunkIndex":0,"rawVectorScore":0.72,"rawVectorRank":1,"channelRanks":{"global_vector":1},"meetsFallbackThreshold":false,"recovered":false,"filterReason":"BELOW_FALLBACK_THRESHOLD"},
    {"reference":"doc-b:ing-b:1","documentId":"doc-b","ingestionId":"ing-b","chunkIndex":1,"rawVectorScore":0.71,"rawVectorRank":2,"channelRanks":{"global_vector":2},"meetsFallbackThreshold":false,"recovered":false,"filterReason":"BELOW_FALLBACK_THRESHOLD"}
  ],
  "candidateDetailsTruncated": false
}
```

The corresponding SSE framing is `event: status` followed by a `data:` line containing this JSON
object. In a persisted trace response, the same object appears as one `steps[]` element; it is not
wrapped in another `data` property.

The schema examples below show the actual event nesting. IDs and values are illustrative and contain
no document text, user data, credentials, or embedding vectors. Optional fields whose values are null
are omitted by the channel and summary event builders; `null` in candidate diagnostics is meaningful
and represents a missing channel rank or score.

```json
{
  "step": "global_keyword",
  "channel": "global_keyword",
  "requestId": "request-example",
  "scope": "AUTHORIZED_GLOBAL_SCOPE",
  "authorizedDocumentVersions": {"doc-a": "ingestion-a", "doc-b": "ingestion-b"},
  "authorizedScopeCount": 2,
  "authorizedScopeTruncated": false,
  "status": "COMPLETED",
  "esCalled": true,
  "esRequestCount": 1,
  "requestSize": 10,
  "count": 2,
  "deduplicatedCount": 2,
  "totalHits": 12,
  "totalHitsRelation": "Eq",
  "durationMs": 48,
  "degraded": false,
  "hits": [
    {"documentId": "doc-a", "ingestionId": "ingestion-a", "chunkIndex": 3, "rank": 1, "rawScore": 18.2},
    {"documentId": "doc-b", "ingestionId": "ingestion-b", "chunkIndex": 1, "rank": 2, "rawScore": 15.7}
  ],
  "hitDetailsTruncated": false,
  "elapsedMs": 4100,
  "eventIntervalMs": 12
}
```

```json
{
  "step": "global_vector",
  "channel": "global_vector",
  "requestId": "request-example",
  "scope": "AUTHORIZED_GLOBAL_SCOPE",
  "authorizedDocumentVersions": {"doc-a": "ingestion-a", "doc-b": "ingestion-b"},
  "authorizedScopeCount": 2,
  "authorizedScopeTruncated": false,
  "status": "COMPLETED",
  "esCalled": true,
  "esRequestCount": 1,
  "requestSize": 10,
  "count": 2,
  "deduplicatedCount": 2,
  "totalHits": 2,
  "totalHitsRelation": "Eq",
  "durationMs": 46,
  "k": 10,
  "numCandidates": 100,
  "degraded": false,
  "hits": [
    {"documentId": "doc-b", "ingestionId": "ingestion-b", "chunkIndex": 1, "rank": 1, "rawScore": 0.84},
    {"documentId": "doc-a", "ingestionId": "ingestion-a", "chunkIndex": 3, "rank": 2, "rawScore": 0.82}
  ],
  "hitDetailsTruncated": false,
  "elapsedMs": 4101,
  "eventIntervalMs": 0
}
```

```json
{
  "step": "scoped_keyword",
  "channel": "scoped_keyword",
  "requestId": "request-example",
  "scope": "DOCUMENT_SCOPE",
  "documentId": "doc-a",
  "documentVersion": "ingestion-a",
  "authorizedDocumentVersions": {},
  "authorizedScopeCount": 0,
  "authorizedScopeTruncated": false,
  "status": "COMPLETED",
  "esCalled": true,
  "esRequestCount": 1,
  "requestSize": 5,
  "count": 2,
  "deduplicatedCount": 2,
  "totalHits": 2,
  "totalHitsRelation": "Eq",
  "durationMs": 12,
  "degraded": false,
  "elapsedMs": 4102,
  "eventIntervalMs": 1
}
```

```json
{
  "step": "query_embedding",
  "requestId": "request-example",
  "status": "SUCCESS",
  "modelId": "embedding-model",
  "provider": "CLOUDFLARE",
  "vectorDimensions": 1024,
  "durationMs": 938,
  "queueWaitMs": 0,
  "embeddingCallCount": 1,
  "sharedRequestResult": true,
  "reusedAcrossScopes": true,
  "degraded": false,
  "elapsedMs": 4102,
  "eventIntervalMs": 0
}
```

```json
{
  "step": "scoped_vector",
  "channel": "scoped_vector",
  "requestId": "request-example",
  "scope": "DOCUMENT_SCOPE",
  "documentId": "doc-a",
  "documentVersion": "ingestion-a",
  "authorizedDocumentVersions": {},
  "authorizedScopeCount": 0,
  "authorizedScopeTruncated": false,
  "status": "COMPLETED",
  "esCalled": true,
  "esRequestCount": 1,
  "requestSize": 5,
  "count": 2,
  "deduplicatedCount": 2,
  "totalHits": 2,
  "totalHitsRelation": "Eq",
  "durationMs": 13,
  "k": 5,
  "numCandidates": 100,
  "degraded": false,
  "elapsedMs": 4103,
  "eventIntervalMs": 0
}
```

```json
{
  "step": "retrieval_fusion",
  "requestId": "request-example",
  "beforeCount": 4,
  "afterCount": 1,
  "duplicatesRemoved": 3,
  "evidenceCandidateCount": 1,
  "globalOutsideSelectedCount": 0,
  "diagnostics": {
    "rrfConstant": 60,
    "keywordWeight": 1.0,
    "vectorWeight": 1.0,
    "finalLimit": 10,
    "globalKeywordCount": 1,
    "globalVectorRawCount": 1,
    "scopedKeywordCount": 1,
    "scopedVectorRawCount": 1,
    "keywordEffectiveCount": 1,
    "vectorEffectiveCount": 1,
    "keywordOnlyCount": 0,
    "vectorOnlyCount": 0,
    "bothCount": 1,
    "fusedCandidateCount": 1,
    "selectedCount": 1,
    "selectedKeywordOnlyCount": 0,
    "selectedVectorOnlyCount": 0,
    "selectedBothCount": 1,
    "keywordBaselineTopK": 1,
    "keywordBaselineScope": "CURRENT_RETRIEVED_CANDIDATE_SET_ONLY",
    "mixedTopK": 1,
    "topKIntersection": 1,
    "mixedAddedCount": 0,
    "keywordRemovedCount": 0,
    "topKRankChangedCount": 0,
    "vectorChangedTopK": false,
    "vectorThreshold": 0.8,
    "vectorThresholdScoreType": "RAW_ES_SCORE_USED_BY_BUSINESS_FILTER",
    "vectorThresholdStage": "BEFORE_RRF_INPUT",
    "vectorScoreConversion": "NONE_IN_APPLICATION_LAYER",
    "vectorRawCountBeforeThreshold": 1,
    "vectorUniqueCountAfterThreshold": 1,
    "vectorUniqueCountBeforeThreshold": 1,
    "vectorUniqueThresholdFilteredCount": 0,
    "vectorThresholdFilteredCount": 0,
    "vectorRawScoreStats": {"count": 1, "min": 0.82, "max": 0.82, "average": 0.82},
    "vectorEffectiveScoreStats": {"count": 1, "min": 0.82, "max": 0.82, "average": 0.82},
    "candidateDetails": [
      {
        "documentId": "doc-a",
        "ingestionId": "ingestion-a",
        "chunkIndex": 3,
        "fileName": "example.txt",
        "globalKeywordRank": 1,
        "globalVectorRank": 1,
        "scopedKeywordRank": 1,
        "scopedVectorRank": 1,
        "effectiveKeywordRank": 1,
        "effectiveVectorRank": 1,
        "keywordRawScore": 18.2,
        "vectorRawScore": 0.82,
        "vectorSimilarity": null,
        "keywordRrfContribution": 0.01639344262295082,
        "vectorRrfContribution": 0.01639344262295082,
        "rrfScore": 0.03278688524590164,
        "finalRank": 1,
        "selected": true
      }
    ],
    "candidateDetailsTruncated": false
  },
  "durationMs": 0,
  "elapsedMs": 4103,
  "eventIntervalMs": 0
}
```

```json
{
  "step": "retrieval_summary",
  "requestId": "request-example",
  "retrievalMode": "HYBRID",
  "degraded": false,
  "degradationReasons": [],
  "embeddingStatus": "SUCCESS",
  "embeddingCallCount": 1,
  "esRequestCount": 4,
  "keywordCandidateCount": 2,
  "vectorCandidateCount": 2,
  "vectorEffectiveCandidateCount": 1,
  "keywordEffectiveCandidateCount": 1,
  "fusedCandidateCount": 1,
  "vectorChangedTopK": false,
  "fusionDiagnostics": {"rrfConstant": 60, "keywordWeight": 1.0, "vectorWeight": 1.0, "finalLimit": 10, "globalKeywordCount": 1, "globalVectorRawCount": 1, "scopedKeywordCount": 1, "scopedVectorRawCount": 1, "keywordEffectiveCount": 1, "vectorEffectiveCount": 1, "keywordOnlyCount": 0, "vectorOnlyCount": 0, "bothCount": 1, "fusedCandidateCount": 1, "selectedCount": 1, "selectedKeywordOnlyCount": 0, "selectedVectorOnlyCount": 0, "selectedBothCount": 1, "keywordBaselineTopK": 1, "keywordBaselineScope": "CURRENT_RETRIEVED_CANDIDATE_SET_ONLY", "mixedTopK": 1, "topKIntersection": 1, "mixedAddedCount": 0, "keywordRemovedCount": 0, "topKRankChangedCount": 0, "vectorChangedTopK": false, "vectorThreshold": 0.8, "vectorThresholdScoreType": "RAW_ES_SCORE_USED_BY_BUSINESS_FILTER", "vectorThresholdStage": "BEFORE_RRF_INPUT", "vectorScoreConversion": "NONE_IN_APPLICATION_LAYER", "vectorRawCountBeforeThreshold": 1, "vectorUniqueCountAfterThreshold": 1, "vectorUniqueCountBeforeThreshold": 1, "vectorUniqueThresholdFilteredCount": 0, "vectorThresholdFilteredCount": 0, "vectorRawScoreStats": {"count": 1, "min": 0.82, "max": 0.82, "average": 0.82}, "vectorEffectiveScoreStats": {"count": 1, "min": 0.82, "max": 0.82, "average": 0.82}, "candidateDetails": [{"documentId": "doc-a", "ingestionId": "ingestion-a", "chunkIndex": 3, "fileName": "example.txt", "globalKeywordRank": 1, "globalVectorRank": 1, "scopedKeywordRank": 1, "scopedVectorRank": 1, "effectiveKeywordRank": 1, "effectiveVectorRank": 1, "keywordRawScore": 18.2, "vectorRawScore": 0.82, "vectorSimilarity": null, "keywordRrfContribution": 0.01639344262295082, "vectorRrfContribution": 0.01639344262295082, "rrfScore": 0.03278688524590164, "finalRank": 1, "selected": true}], "candidateDetailsTruncated": false},
  "retrievalDurationMs": 4200,
  "globalKeywordExecuted": true,
  "globalVectorExecuted": true,
  "keywordQueryExecuted": true,
  "vectorQueryExecuted": true,
  "elapsedMs": 4201,
  "eventIntervalMs": 0
}
```

```json
{
  "step": "evidence_candidate_snapshot",
  "requestId": "request-example",
  "mode": "DIRECT",
  "candidateCount": 1,
  "fingerprint": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
  "candidates": [{"rank": 1, "reference": "doc-a:ingestion-a:3", "documentId": "doc-a", "ingestionId": "ingestion-a", "chunkIndex": 3, "score": 18.2}],
  "elapsedMs": 4201,
  "eventIntervalMs": 0
}
```

```json
{
  "step": "answer_context_sources",
  "requestId": "request-example",
  "mode": "DIRECT",
  "candidateCount": 1,
  "sourceCount": 1,
  "sources": [{"citation": 1, "reference": "doc-a:ingestion-a:3", "documentId": "doc-a", "ingestionId": "ingestion-a", "chunkIndex": 3, "originalLength": 1200, "inputLength": 1200, "truncated": false, "ranges": ["0:1200"], "retrievalRank": 1}],
  "excluded": [],
  "fingerprint": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
  "elapsedMs": 4202,
  "eventIntervalMs": 1
}
```

```json
{
  "step": "answer_citation_mapping",
  "requestId": "request-example",
  "mode": "DIRECT",
  "providedSourceCount": 1,
  "citedSourceCount": 1,
  "providedReferences": ["doc-a:ingestion-a:3"],
  "citedSources": [{"citation": 1, "reference": "doc-a:ingestion-a:3", "documentId": "doc-a", "ingestionId": "ingestion-a", "chunkIndex": 3}],
  "invalidCitationNumbers": [],
  "elapsedMs": 4300,
  "eventIntervalMs": 0
}
```

Interpretation notes for clients:

* `durationMs` is the producer-measured task duration. `eventIntervalMs` is the monotonic interval
  between two emitted events. `elapsedMs` is monotonic time from request start. They are independent;
  never use the event interval as a substitute for task duration.
* Retrieval is parallel. The global keyword task runs independently while the shared query embedding
  is prepared; vector tasks start after the embedding is ready. Events are emitted as results become
  available and then collected into fusion. Event order is therefore not task start order, and task
  durations must not be added to estimate request duration. `retrievalDurationMs` measures the
  retrieval session's elapsed wall time, including waits.
* Channel `count` is returned hit rows; `deduplicatedCount` is unique `(documentId, ingestionId,
  chunkIndex)` identities within that channel response. Fusion-level modality counts are distinct
  identities after merging scoped/global results and applying the vector threshold.
* `keywordOnlyCount`, `vectorOnlyCount`, and `bothCount` describe effective modality-set membership.
  They do not mean a source was selected by a model. `selected*Count` applies the same categories to
  the limited mixed result.
* `mixedAddedCount`/`keywordRemovedCount` compare TopK membership; `topKRankChangedCount` compares
  order among shared members. `vectorChangedTopK` can be true with unchanged membership if order
  changed, or with unchanged order if membership changed.
* `keywordRawScore` and `vectorRawScore` are ES hit scores for their respective channels;
  `vectorSimilarity` is currently null; `rrfScore` is the rank-based fusion score. Do not compare
  keyword and vector raw scores with each other.
* The stable Chunk reference is `documentId:ingestionId:chunkIndex`. `citation` is assigned from 1
  over the final source list, after selection. It is neither the candidate rank nor `chunkIndex`.
* In `DIRECT`, `answer_context_sources.sources` are authorized original candidates made available to
  the final answer model without independent semantic evidence review. In `REVIEWED`, final source
  meaning comes from the accepted/uncertain evidence-review flow; `answer_context_sources` is not
  emitted by the current reviewed branch. `answer_citation_mapping` describes the final source list
  for either mode.
* Candidate diagnostics are bounded: global channel hit details at 50 (`hitDetailsTruncated`), and
  fusion candidate details at 100 (`candidateDetailsTruncated`). The TopK baseline is computed only
  from candidates already retrieved for this request.
* A channel event with a `ChannelMetric` sets `degraded` for `FAILED` and `NOT_EXECUTED` statuses.
  The separate abbreviated skipped-event helper currently emits `degraded: false` with
  `status: NOT_EXECUTED`. Treat `status` and `reason` as authoritative for skip/failure handling;
  this is an existing backend field inconsistency documented here, not normalized by the client.

Trace timing fields have distinct meanings: `durationMs` is included only when the producer measured
the task itself; `eventIntervalMs` is the monotonic interval since the preceding Trace event; and
`elapsedMs` is monotonic time since request start. Consumers must not infer task duration from
`eventIntervalMs`. `query_embedding` reports one shared request-level call, model ID, dimensions,
status, task duration, and a safe failure category. No vector or credential is returned. Historical
Trace records may lack the added fields. Failed or skipped channels are distinguishable from a
successful zero-result search. Authorization or scope validation failure remains a request error
and never broadens the search.

Evidence assessment sends complete short Chunks and bounded source windows for long Chunks.
The windows favor explicit high-confidence identifiers and are separated when source spans are
nonadjacent. `contentPreview` remains a display-only excerpt. The answer context uses the same
effective source text as evidence assessment. `evidence_candidate_input` Trace steps report the
candidate's one-based index, document/version/Chunk identity, original and sent lengths, source
ranges, truncation strategy, and identifier association state; they do not expose full text.
`evidence_validation` distinguishes model-selected references from Java-validated and final
references, maps each candidate to validated need IDs, lists uncovered needs, and reports the
candidates reviewed by the bounded recovery assessment. A confirmed
different target cannot be cited as support for an explicitly requested identifier. When the
existing route does not request cross-document identity analysis, Trace emits
`identity_assessment_skipped` rather than an assessment-completed message.

### Frontend conversation flow

The chat page supports multiple independent conversations. The frontend owns the **currently selected
conversation ID**; the backend owns its message history. Send the ID on every question, including
follow-up questions. Do not send prior messages in the request.

| User action | Frontend request | What to do with the response |
| --- | --- | --- |
| Open chat page or refresh | `GET /api/chat/conversations/page?page=0&size=20` | Render `items` in their returned order (newest activity first). Show `title` or a placeholder for an empty/old conversation; `lastQuestion` is a short preview. Keep the selected ID if it still exists; otherwise select one or show an empty chat. Request further pages only as needed. |
| Click **New chat** | `POST /api/chat/conversations` with bearer token and no body | Save the returned `conversationId` as the active ID and clear the displayed messages. This creates an empty conversation; it does not send a question. |
| Send a question | `POST /api/chat/ask/stream` (or `/api/chat/ask`) with `question` and the active `conversationId` | Append the answer and optional sources to the active conversation. Refresh the conversation list if you show recent activity. |
| Select an existing conversation | `GET /api/chat/conversations/{conversationId}/messages/page?page=0&size=20&order=newest` | Page 0 contains the most recent turns, returned newest to oldest. Reverse this page for chronological display; prepend older pages when the user scrolls up. Pass this ID with subsequent questions. |
| Inspect a wrong answer | `GET /api/chat/conversations/{conversationId}/traces?page=0&size=20` | Show the route, retrieval query, candidate judgments, timings, and error for each recent question. Match live status events using `requestId`. |
| Delete a conversation | `DELETE /api/chat/conversations/{conversationId}` | Remove it from the list. If it was active, clear its messages and select another conversation or show the empty state. |

All chat endpoints require `Authorization: Bearer <accessToken>`. A conversation belongs to the
authenticated user: IDs belonging to another user or no longer present cannot be read, used for
questions, or deleted. On `400`, show the returned `error` and refresh the list because the
conversation may have expired or been deleted. On `401`, return to login. A client should not
invent an ID; always use one returned by `POST /api/chat/conversations` or the list endpoint.

```http
POST /api/chat/conversations
Authorization: Bearer <accessToken>

HTTP/1.1 201 Created
Content-Type: application/json

{"conversationId":"df6a1786-54c1-4dd5-849e-5c362997a26e","updatedAt":"2026-11-14T08:30:00Z","title":null,"lastQuestion":null}
```

`GET /api/chat/conversations` remains a compatible unpaged array response; its items now also
include `title` and `lastQuestion`. New pages should use
`GET /api/chat/conversations/page?page=0&size=20`, which returns the standard page object:

```json
{"items":[{"conversationId":"df6a1786-54c1-4dd5-849e-5c362997a26e","updatedAt":"2026-11-14T08:35:00Z","title":"李二龙工作状态怎么样？","lastQuestion":"请解释报告里的项目进展"}],"page":0,"size":20,"totalElements":1,"totalPages":1}
```

`page` starts at `0`; `size` must be `1`–`100` (default `20`). Items are ordered by
`updatedAt` descending. `updatedAt` is an ISO 8601 UTC timestamp, set when the conversation
is created and updated after each completed answer. `title` comes from the first completed
question, with whitespace collapsed and at most 80 characters; `lastQuestion` comes from the
latest completed question and is at most 160 characters. Both are `null` before the first
completed answer. For older conversations without stored previews, the backend derives them
from the first and last retained turns when available. They are display previews, not
model-generated summaries. Use `conversationId` as the stable key.

`GET /api/chat/conversations/{conversationId}/messages` returns `200 OK` and
an array in oldest-to-newest order, for example:

```json
[{"question":"李二龙是谁？","answer":"李二龙是一名 Java 开发工程师。[1]"}]
```

`GET /api/chat/conversations/{conversationId}/messages` remains the recent-turn response
for existing clients. For full history within the conversation's lifetime, use
`GET /api/chat/conversations/{conversationId}/messages/page?page=0&size=20`. It returns
`{"items":[{"question":"...","answer":"..."}],"page":0,"size":20,"totalElements":12,"totalPages":1}`
in oldest-to-newest order by default for existing clients. To load the most recent turns first,
send `order=newest`: page 0 contains the newest turns and each page's `items` are newest to oldest.
For example, if a conversation has questions Q1, Q2, Q3, then
`?page=0&size=2&order=newest` returns `[Q3,Q2]` and page 1 returns `[Q1]`.
The frontend should reverse each returned page before displaying messages in chat order.
`order` accepts only `oldest` (default) or `newest`; other values return `400`.
`page` starts at `0`; `size` must be `1`–`100`. Use `totalElements` to show the exact number of
completed turns and request further pages. Older turns saved before
the archive feature was added cannot be reconstructed if they were already trimmed.

History endpoints return completed question/answer pairs, not source cards or partial stream
tokens. Keep sources from the live response if they need to remain visible while the page stays
open. `DELETE /api/chat/conversations/{conversationId}` returns `204 No Content` and removes
the conversation, its turns, and its execution traces. A newly created conversation has no
messages. The backend retains all completed turns in a paged archive for the conversation's
24-hour inactivity lifetime; it sends only the latest 10 to the model by default. A completed
turn refreshes the archive TTL. `CHAT_HISTORY_MAX_TURNS` controls the model's recent context
window, and `CHAT_HISTORY_TTL` controls expiration. The frontend can rebuild the message list
after a refresh by paging through the archive; it need not persist conversation messages.

`GET /api/chat/conversations/{conversationId}/traces?page=0&size=20` uses the same page format
and returns up to the latest 100 execution traces for that conversation, newest first. Each item has
`requestId`, `question`, `status` (`COMPLETED` or `FAILED`), `startedAt`, `finishedAt`, `steps`,
and `error` (null on success). `steps[]` contains the same status details as the live stream,
including `elapsedMs` since request start, `eventIntervalMs` since the preceding step, and
`durationMs` only when measured by the event producer. Historical records may have only the former
`durationMs` field, which represented the preceding event interval. This
lets the page show a compact progress list and an expandable troubleshooting view. Traces
expire with the active conversation. This endpoint never returns model credentials or the
full model prompts.

The synchronous `POST /api/chat/ask` response contains the completed answer and sources; it does not
embed execution status events in its response body. Authenticated requests with a conversation ID
still save a Trace that can be fetched from the history endpoint above. For live progress, consume
the `status` events from `/api/chat/ask/stream`.

For compatibility, an ask request without `conversationId` still uses the old implicit
per-user history, which does not appear in `GET /api/chat/conversations`. The chat page should
always create or select an explicit conversation before sending a question.

### Where the frontend uses it

Use `POST /api/chat/ask` for two conversation flows:

| Page or action | Request | Backend behavior | Frontend display |
| --- | --- | --- | --- |
| Ordinary chat or general knowledge | Send `question`; `mode: "CHAT"` or `"GENERAL"` explicitly skips document search. | The backend may use relevant conversation history but does not search document summaries. | Show `answer`; `sources` is `[]`. |
| Question over indexed documents | Send `question`; omitted mode lets the backend route automatically, or use `mode: "DOCUMENT"` to require document evidence. Do not send `documentId` unless the user selected a specific file. | For a document route, it searches summaries, selects candidate files, searches their chunks, and checks evidence sufficiency. | Show `answer` and source cards when evidence was selected. |
| Question about one selected document | Send `question` and that document's `documentId`. | If routed to document search, retrieval is restricted to that document. | Show the answer and selected source cards. |
| Question within one library or a selection of files | Send `knowledgeBaseId` or `documentIds` with `question`. | Document retrieval stays within the selected and authorized scope. | Show only sources returned by the server. |

The server resolves the caller's current readable document IDs before document retrieval. An
omitted selector never means unrestricted access. An explicit unauthorized document or library
returns `403`; an empty permitted scope yields no document evidence. Changing grants also removes
no-longer-readable source turns from conversation message views and reusable context. The frontend
should refresh library choices after a permission change.

For model-generated answers, the administrator must have at least one enabled `CHAT` or `ANSWER`
model assignment. When routing selects document evidence, retrieval uses keyword matching and
adds semantic retrieval when `EMBEDDING` is configured. Both chat endpoints store completed turns in Redis under the
authenticated user and supplied conversation ID. The frontend sends the current `question`,
active `conversationId`, and bearer token; it does not send prior messages. Before answering,
the backend reads recent turns and uses them to resolve references and build a standalone retrieval
question. It then screens the turns for supplemental history using the resolved question, so a
relevant entity is not discarded before pronouns are resolved. The original question remains
unchanged for answer generation. In automatic mode, `GENERAL` and `HISTORY` skip summary search;
`DOCUMENT` and `BOTH` search summaries. `CHAT` and `GENERAL` modes explicitly skip document search.
`DOCUMENT` requires document evidence; `HYBRID` may use general knowledge but must distinguish it
from document facts; `UNCERTAIN` allows a summary lookup to assist routing. A summary hit alone is
not evidence and does not determine the final answer strategy. If `ROUTING` is not assigned, the
selected `ANSWER`/`CHAT` model performs these steps. The frontend does not choose the automatic route.
The router returns a structured decision with `route`, `searchQuery`, `reason`, and optional
`documentHint`. `searchQuery` is rewritten using recent conversation context and drives summary-profile
search only when the automatic or explicit mode requests document lookup. When the question explicitly names a filename including its
extension, `documentHint` checks saved filenames
using an indexed exact match; a single matching document restricts summary-profile search to
that document ID. An explicit `documentId` supplied by the frontend also restricts profile
search to that document. Otherwise, ES searches one summary profile per uploaded file and
returns at most `rag.chat.document-profile-candidates` candidate files. The routing model reads
those file descriptions and chooses up to `rag.chat.document-selection-limit` relevant document
IDs with a reason for each decision. Keyword and, when configured, vector chunk retrieval run only
inside those selected files. If the initial summary search is empty, a bounded wider search using
the original question may be attempted. If selected files yield partial or insufficient evidence,
the backend can expand summary candidates and Chunk results within the configured limits. It does
not search outside an explicitly selected document. File descriptions are
never treated as answer evidence; the final answer uses accepted chunks.

Older documents without summary profiles are not eligible for document retrieval until uploaded
again. Reupload with the same `documentId` replaces the old chunk generation and adds its profile;
deletion removes both.

For `HISTORY`, the latest selected turns and the **exact archived total turn count** are passed
as conversation context; ES is not called. For `DOCUMENT`, only selected files and passages accepted
by relevance and evidence checks support factual claims. For `BOTH`, relevant history and accepted
document passages are supplied together. `GENERAL` does not search the knowledge base. The answer
model receives the **original user question**; the standalone rewritten query is used for retrieval.
An evidence assessment reports `SUFFICIENT`, `PARTIAL`, or `INSUFFICIENT`; bounded expansion is
controlled by configuration. A failed routing, retrieval, relevance, or evidence check returns an
error rather than being treated as an empty result.

`rag.chat.history-max-turns` in `application.yml` defaults to `10` and can be set through
`CHAT_HISTORY_MAX_TURNS`. `rag.chat.history-ttl` defaults to `24h` and can be set through
`CHAT_HISTORY_TTL`. The backend sends at most that many completed question/answer pairs to the
model; the paged archive retains all completed turns until expiry. A successful turn refreshes
the TTL; failed or interrupted turns are not saved as conversation messages.
Different conversation IDs have independent histories, even for the same user. The frontend
should provide New chat and conversation switching controls.

Document retrieval controls are under `rag.chat`: `document-profile-candidates` defaults to `5`
(`RAG_DOCUMENT_PROFILE_CANDIDATES`), `document-selection-limit` defaults to `3`
(`RAG_DOCUMENT_SELECTION_LIMIT`), `retrieval-expansion-enabled` defaults to `true`
(`RAG_RETRIEVAL_EXPANSION_ENABLED`), and `retrieval-expansion-max` defaults to `1`
(`RAG_RETRIEVAL_EXPANSION_MAX`). Profile search is capped at 20 candidates and Chunk retrieval at
10 results per selected document. Expansion adds candidate documents only after evidence review;
an explicit `documentId` remains the hard search boundary.

In automatic mode, provisional `DOCUMENT`, `BOTH`, or `UNCERTAIN` routes search summaries. Explicit
`CHAT` and `GENERAL` skip document search; explicit `DOCUMENT` and `HYBRID` search summaries, and
`UNCERTAIN` allows a lightweight summary lookup. Chunk retrieval stays inside selected summaries
and an explicitly supplied `documentId`. In strict document mode, if no passages are accepted, the
answer model receives no document context and the API returns `sources: []` with a no-evidence
response. `HYBRID` can still provide general analysis but must label it separately from document facts.
When ES returns candidates, the backend builds a finite set of factual needs independently from
the model's evidence response. The evidence model returns one item per need, with a status and
support references to one-based candidate positions. Each support includes `kind` (`FACT` or
`SUBJECT`) and a verbatim continuous excerpt. A subject excerpt can establish attribution but
cannot prove a requested fact. Java checks need IDs, candidate positions, excerpt authenticity in
both the submitted window and original Chunk, and confirmed identifier or subject conflicts.
Only verified factual support counts toward coverage. The backend computes `SUFFICIENT`,
`PARTIAL`, or `INSUFFICIENT` from those validated needs; it does not trust the model's overall
status by itself. A legacy response containing only candidate indexes is treated as unverified
and cannot authorize document evidence.

The evidence assessment prompt is built by `ChatCompletionClient.compactEvidencePrompt` in source
code. The current implementation has no database prompt lookup, Prompt Center integration, or
runtime prompt override for this task, so no separate prompt record update is required. The
response shape is `{"s":"PARTIAL","items":[{"id":"N1","status":"SUPPORTED",
"supports":[{"p":1,"kind":"FACT","quote":"verbatim source excerpt"}]}]}`. `p` is a
one-based index into the exact candidate list sent in that assessment call; the quote must match
a continuous source span. Missing, duplicate, unknown, or invalid need/reference data cannot
raise Java-computed coverage.

If factual needs remain uncovered and the original candidate pool contains likely evidence, the
backend performs one bounded, focused evidence review and preserves previously verified evidence.
The request-level allowance is shared with later retrieval expansion. Only verified passages
appear in `sources` and the final answer context. For partial coverage, the answer context tells
the model which facts remain unconfirmed. A failed evidence check returns `502` rather than
treating candidates as relevant. The frontend should render `sources` so users can inspect the
passages used.

For the frontend: the main question box sends `question` and the active `conversationId`;
the backend decides whether to search documents. Use `documentId` only for an explicit "ask this document" feature.
If the UI offers a separate general-chat action, send `mode: "CHAT"` explicitly. In document
mode, optionally provide a `topK` control. `temperature` and `maxTokens` apply to both modes. Disable Send while
the request is running. On `200`, display `answer`; in document mode render each `sources[]` item
with its file name, available page/section, and passage text.

```http
POST /api/chat/ask
Authorization: Bearer <accessToken>
Content-Type: application/json

{"question":"What is the access policy?","conversationId":"df6a1786-54c1-4dd5-849e-5c362997a26e","mode":"DOCUMENT","documentId":"company-handbook","topK":5,"temperature":0.2,"maxTokens":1024}
```

| Field | Required | Default | Constraint |
| --- | --- | --- | --- |
| `question` | Yes | — | Non-blank, at most 2,000 characters after trimming. |
| `conversationId` | For the conversation UI | Legacy implicit per-user history if omitted | UUID returned by the new-conversation or list endpoint. Must belong to the authenticated user. Pass the same ID for every turn of that conversation. |
| `mode` | No | Auto | `CHAT`, `GENERAL`, `DOCUMENT`, `HYBRID`, or `UNCERTAIN`. Omitted means automatic routing. `CHAT` and `GENERAL` skip document search; `DOCUMENT` requires document evidence; `HYBRID` may combine document facts with clearly labeled general analysis; `UNCERTAIN` permits a summary lookup to assist routing. |
| `documentId` | No | All readable documents | Exact document ID; at most 200 characters. Limits document retrieval to this document; unauthorized existing ID returns `403`. |
| `knowledgeBaseId` | No | All readable bases | UUID of one readable base. Limits document retrieval to that base; unauthorized existing ID returns `403`. |
| `documentIds` | No | All readable documents | Array of up to 100 document IDs, each nonblank and at most 200 characters. Limits document retrieval to these documents. `[]` is an empty search scope. If `documentId` is also sent, it must appear in this array. IDs must belong to the selected `knowledgeBaseId` when one is sent. |
| `topK` | No | `5` | Number of passages in `DOCUMENT` mode, `1`–`10`. |
| `temperature` | No | `0.2` | Sampling value, `0`–`2`. |
| `maxTokens` | No | Omitted | Optional application output budget for the final answer. If omitted, the backend does not send a token-budget field and the provider uses its default. If supplied, the positive value is forwarded without an application-defined maximum. |

Status: `200 OK`. In `CHAT` or `GENERAL` mode, `sources` is `[]`. In document-backed modes, `sources` contains the
accepted document passages in citation order. The model is instructed to use relevant document
facts first, cite their source numbers, and distinguish any general-knowledge answer from document
content. The model may decide the retrieved candidates do not answer the question; do not present
every returned candidate as an actually cited source. The model receives
at most the first 1,500 characters of each passage; the response contains each full passage.
For retrieval, only the first 500 characters of `question` are used, while the model receives
the full question. Use `fileName`, `documentId`, `chunkIndex`, and `sourceReferences` to render
source cards. Display `answer` as text; citation markers such as `[1]` refer to the corresponding
one-based position in `sources`. The backend asks the model to cite sources, but does not verify
that every claim has a citation. The API does not provide source-file download or page-opening
links, so show source locations as labels unless the frontend has its own viewer.

```json
{
  "answer": "The policy requires staff approval before access is granted. [1]",
  "sources": [
    {
      "documentId": "company-handbook", "ingestionId": "ing-1",
      "fileName": "handbook.pdf", "documentType": "PDF", "chunkIndex": 4,
      "content": "Staff need approval before access is granted.",
      "startOffset": 1200, "endOffset": 1244,
      "sourceReferences": [{"pageNumber":3,"slideNumber":null,"sheetName":null,
        "sectionTitle":null,"elementType":"PAGE","sourceUrl":null,
        "sourceTitle":null,"webPageNumber":null}],
      "score": 0.87
    }
  ]
}
```

When a document route has no accepted passages, the backend does not call the answer model.
It returns a fixed no-evidence response with `sources: []`, preventing a general-knowledge guess
from being presented as a document-based answer. Retrieval or provider errors return an error. Handle failures as follows:

| Status | Meaning | Frontend action |
| --- | --- | --- |
| `400` | Missing or invalid question or parameter, or unknown/expired conversation ID. | Preserve the entered question and show `error`; refresh the conversation list if its ID is invalid. |
| `401` | Login session missing or expired. | Return to login. |
| `502` | Embedding, Elasticsearch retrieval, or chat provider failed. For chat provider HTTP errors, `error` includes the upstream status and a short reason: `400` invalid request or model capability, `401`/`403` token or permission, `404` account URL or model, `410` retired model, `429` rate limit or quota. | Keep the question and show `error`; offer Retry for transient failures. For `410`, direct the administrator to select an active model ID. |
| `503` | Neither `CHAT` nor `ANSWER` resolves to an enabled model, or the selected model credential cannot be decrypted. | Preserve the backend `error` message; tell the administrator to check the assignments, enabled connection, and server encryption key. |

Only Cloudflare
Workers AI, OpenAI, DeepSeek, and Alibaba Cloud Model Studio compatible chat endpoints are
currently supported by the answer client.

```javascript
const response = await fetch("/api/chat/ask", {
  method: "POST",
  headers: {
    Authorization: `Bearer ${accessToken}`,
    "Content-Type": "application/json",
  },
  body: JSON.stringify({ question, conversationId: activeConversationId, mode: "DOCUMENT", documentId: selectedDocumentId || null }),
});
const data = await response.json();
if (!response.ok) throw new Error(data.error ?? "Question could not be answered");
// Render data.answer as text and data.sources as source cards.
```

```shell
curl -X POST http://localhost:8080/api/chat/ask \
  -H 'Authorization: Bearer session-token' -H 'Content-Type: application/json' \
  -d '{"question":"What is the access policy?","conversationId":"df6a1786-54c1-4dd5-849e-5c362997a26e","mode":"DOCUMENT","topK":5}'
```

For ordinary chat, send `{"question":"你好","mode":"CHAT","conversationId":"<active-id>"}`. For a RAG question across
the caller's readable documents, send `{"question":"请总结李二龙的简历","conversationId":"<active-id>"}`; no `documentId` is needed. Display
`answer` and any `sources` returned. A follow-up can still send only its latest question:
`{"question":"他做过什么？","conversationId":"<same-active-id>"}`. The backend resolves the reference using that conversation's recent turns.

### Stream the answer and show progress

`POST /api/chat/ask/stream` accepts the **same JSON request** and bearer token as
`POST /api/chat/ask`. It responds with `Content-Type: text/event-stream`. Use this endpoint
for the main conversation UI. The existing synchronous endpoint remains available for callers
that need one JSON response.

The stream sends named SSE events in execution order. `status` events describe completed
decisions or the step now running. Automatic `GENERAL`/`HISTORY` and explicit `CHAT`/`GENERAL`
skip summary search. `DOCUMENT`, `BOTH`, `UNCERTAIN`, and explicit `DOCUMENT`/`HYBRID` may search
summaries; summary hits are candidates only and do not decide the final answer strategy:

| Event | Example `data` JSON | Frontend behavior |
| --- | --- | --- |
| `status` | `{"step":"started","message":"Preparing question"}` | Show immediate progress and keep this event's `requestId` for diagnostics. |
| `status` | `{"step":"selecting_answer_model","message":"Resolving the answer model"}` | Show that the backend is resolving a model for this turn. |
| `status` | `{"step":"answer_model_selected","purpose":"CHAT","provider":"CLOUDFLARE","modelId":"..."}` | Show the preliminary model. The final model can change after document evidence is selected; credentials are not included. |
| `status` | `{"step":"history_loading","message":"Loading recent conversation history"}` | Show history access is in progress before it completes. |
| `status` | `{"step":"history_loaded","message":"Loaded conversation history","turnCount":2,"totalTurns":12}` | Show context-window count and total completed turns. |
| `status` | `{"step":"routing_model_resolving","message":"Resolving the routing model"}` | Show model-assignment resolution before the route call starts. |
| `status` | `{"step":"routing_model_selected","purpose":"ROUTING","provider":"CLOUDFLARE","modelId":"..."}` | Show which model will perform route classification and query rewriting. |
| `status` | `{"step":"routing","message":"Resolving references from recent conversation and preparing a standalone question"}` | Show reference resolution and query rewriting using bounded recent history. |
| `status` | `{"step":"route_decided","provisionalRoute":"UNCERTAIN","reason":"Specific entity facts may come from uploaded material","hasRetrievalQuery":true,"retrievalQueryLength":18}` | Show the routing model's initial decision and short reason. The query text is not emitted in this event. |
| `status` | `{"step":"history_assessing","message":"Selecting supplemental history relevant to the resolved question","turnCount":2}` | Show that history is filtered after the query is resolved. |
| `status` | `{"step":"history_selected","message":"Selected relevant history","turnCount":0,"contextTurnCount":2,"selectionReason":"DOCUMENT_CONTEXT_ONLY","decisions":[]}` | A document-only route can pass up to three recent turns to the final model as unverified context without a separate history-selection model call. Prior answers must be checked against current document passages before reuse. History or mixed routes can select evidence turns and include decisions here. |
| `status` | `{"step":"metadata_filters","message":"Validated document metadata filters","proposedCount":1,"appliedFields":["project_name"],"rejectedFields":[]}` | Show which business Metadata fields the backend accepted. Values are omitted because Metadata can contain sensitive information. Unregistered model-proposed fields are discarded. |
| `status` | `{"step":"document_filter","message":"Checked document titles","hint":"resume.pdf","matchCount":1,"applied":true}` | Present when the router identifies an explicit filename; shows whether ES was narrowed. `matchCount` is capped at 2 because only uniqueness matters. |
| `status` | `{"step":"document_filter_started","message":"Checking an explicitly named filename"}` | Show the exact-filename database lookup is in progress. |
| `status` | `{"step":"retrieval_plan","provisionalRoute":"UNCERTAIN","summarySearchEnabled":true,"reason":"DOCUMENT_LOOKUP_REQUIRED_BY_ROUTE_OR_MODE","mode":"AUTO","explicitDocumentScope":false}` | Shows why document-summary search will run or be skipped. This is the key event for diagnosing a request that did not enter RAG. |
| `status` | `{"step":"document_profile_search_started","queryLength":18,"candidateLimit":5,"documentScoped":false,"metadataFilterFields":[]}` | Shows summary-search inputs without exposing the query or metadata values. |
| `status` | `{"step":"document_profiles","message":"Found candidate documents","candidateCount":2,"candidates":[{"documentId":"resume","fileName":"resume.pdf","summary":"Java resume...","score":2.1}]}` | Show file-level matches from the summary index. It runs only when automatic routing or explicit mode requests document lookup. An explicit document ID restricts the search to that file. |
| `status` | `{"step":"document_selection_started","candidateCount":2}` | Show that the backend is asking the model to assess summary candidates. |
| `status` | `{"step":"document_profiles_expanded","candidateCount":8,"limit":10}` | Show the bounded wider summary search when the first summary search is empty or evidence later needs expansion. |
| `status` | `{"step":"document_profile_expansion_started","limit":10,"expansionCount":1}` | Show that the bounded summary retry has started. |
| `status` | `{"step":"document_selection","message":"Selected documents from summaries","selectedCount":1,"fallback":false,"decisions":[{"documentId":"resume","fileName":"resume.pdf","accepted":true,"reason":"Summary matches the requested topic"}]}` | Show which files the routing model chose and why. If no candidate remains after the bounded search, Chunk search is skipped. |
| `status` | `{"step":"document_selection_expanded","selectedCount":2,"documentScope":["resume","projects"]}` | Show the updated document scope after evidence-based candidate expansion. |
| `status` | `{"step":"searching","message":"Searching documents","query":"李二龙做过什么？","documentScope":["resume"]}` | Show the actual chunk query and selected document IDs. An empty scope means no chunk search will run. |
| `status` | `{"step":"retrieved","message":"Found document candidates","candidateCount":1,"candidates":[{"documentId":"doc-a","fileName":"example.txt","chunkIndex":2,"score":0.77,"rawEsScore":0.77,"scoreType":"ES_HIT_SCORE","retrievalStatus":"VECTOR_FALLBACK","contentPreview":"Original passage preview..."}]}` | Show the final candidate list before answer-context selection. `retrievalStatus` is `NORMAL` or `VECTOR_FALLBACK`; the latter is unverified. `contentPreview` is limited to 500 characters and is display-only. |
| `status` | `{"step":"global_vector","channel":"global_vector","status":"COMPLETED","esCalled":true,"esRequestCount":1,"requestSize":10,"count":8,"totalHits":8,"totalHitsRelation":"Eq","durationMs":34,"k":10,"numCandidates":100}` | Show actual vector channel execution, task duration, bounded result count, and ES kNN parameters. `NOT_EXECUTED` with a reason is different from a completed zero-result query. |
| `status` | `{"step":"query_embedding","status":"SUCCESS","modelId":"embedding-model","vectorDimensions":1024,"durationMs":1520,"embeddingCallCount":1,"sharedRequestResult":true}` | Show the single request-scoped embedding call and its model, dimensions, and measured execution time. |
| `status` | `{"step":"retrieval_fusion","diagnostics":{"rrfConstant":60,"keywordOnlyCount":2,"vectorOnlyCount":1,"bothCount":5,"vectorThresholdFilteredCount":3,"candidateDetails":[...]}}` | Expand to inspect bounded ranks, raw channel scores, RRF contributions, final ranks, threshold effects, and the current-candidate keyword baseline comparison. The comparison is diagnostic and does not alter results. |
| `status` | `{"step":"retrieval_summary","retrievalMode":"HYBRID","degraded":false,"esRequestCount":4,"fusedCandidateCount":10,"vectorChangedTopK":true}` | Show the request's retrieval mode, fallback state, request counts, and whether vector results changed the candidate set or ranking. |
| `status` | `{"step":"evidence_assessing","candidateCount":5}` | Show that retrieved passages are being checked for support. |
| `status` | `{"step":"evidence_assessed","candidateCount":5,"acceptedCount":2,"sufficiency":"PARTIAL","expansionCount":0}` | Show whether accepted passages cover all requested factual parts. |
| `status` | `{"step":"evidence_needs","needs":[{"id":"N1","target":"ABC12","fact":"the interval","open":false}]}` | Show the finite factual needs constructed from the current question. |
| `status` | `{"step":"evidence_candidate_input","index":1,"documentId":"resume","ingestionId":"version-id","chunkIndex":2,"originalLength":1800,"inputLength":1800,"truncated":false,"strategy":"FULL","association":"EXACT_MATCH","targetsInInput":["ABC12"],"ranges":["0:1800"]}` | Inspect the stable candidate identity and whether its submitted text contains explicit targets. `contentPreview` remains a display-only excerpt. |
| `status` | `{"step":"evidence_validation","modelSuggestedSufficiency":"SUFFICIENT","coverageStatus":"PARTIAL","candidateNeedCoverage":[{"reference":"resume:version-id:2","modelSelected":true,"accepted":true,"supportedNeedIds":["N1"],"reason":"Validated factual quotation"}],"uncoveredNeedIds":["N2"],"recoveryTriggered":true,"recoveryCandidateReferences":["resume:version-id:2"],"finalEvidenceReferences":["resume:version-id:2"]}` | Distinguish the model's recommendation from Java-validated need coverage and final evidence references. |
| `status` | `{"step":"retrieval_expansion","reason":"PARTIAL","expansionCount":1,"documentScope":["resume"]}` | Show a bounded retry when evidence is partial or insufficient; scope remains within selected documents. |
| `status` | `{"step":"chunk_search_expansion_started","candidateLimit":10,"documentScope":["resume"]}` | Show the expanded Chunk search is running. |
| `status` | `{"step":"evidence_reassessing","candidateCount":8}` | Show that expanded passages are being checked again. |
| `status` | `{"step":"evidence_reassessed","sufficiency":"SUFFICIENT","expansionCount":1}` | Show the result after expanded candidates are checked again. |
| `status` | `{"step":"evidence_selected","message":"Selected document evidence","sourceCount":1,"decisions":[{"documentId":"resume","fileName":"resume.pdf","chunkIndex":2,"accepted":true,"reason":"Contains the requested experience"}]}` | Show each candidate's accepted/rejected decision and reason. |
| `status` | `{"step":"route_selected","message":"Selected final answer sources","route":"DOCUMENT","mode":"AUTO","evidenceStatus":"SUFFICIENT","searchQuery":"standalone retrieval question"}` | Show the final evidence-source route after evidence assessment. `mode` is the explicit answer mode or `AUTO`. |
| `status` | `{"step":"final_answer_model_selected","purpose":"ANSWER","provider":"CLOUDFLARE","modelId":"..."}` | Show the model used for final generation. Document-backed answers use the configured `ANSWER` model when available, otherwise the selected `ROUTING` model. |
| `sources` | `[{"documentId":"...","fileName":"resume.pdf", ...}]` | Render the final source list. In `REVIEWED`, sources follow evidence review; in `DIRECT`, sources are authorized original candidates not independently semantically reviewed. An empty array means no document passages were provided. |
| `status` | `{"step":"generating","message":"Generating answer","sourceCount":2}` | Switch the indicator to answer generation. |
| `token` | `{"text":"李二龙"}` | Append `text` to the visible answer as it arrives. Do not replace prior text. |
| `status` | `{"step":"answer_withheld","message":"No relevant document evidence was found; the answer will not be guessed"}` | Show this when a document question has no accepted passages. The backend sends a fixed no-evidence response and does not call the answer model. |
| `status` | `{"step":"answer_generated","message":"Answer generated","answerLength":128}` | Model generation finished. `durationMs` is present only when generation code measures its own task duration. |
| `status` | `{"step":"saving_conversation","message":"Saving the completed turn to conversation history"}` | Show the completed answer is being saved for later turns. |
| `status` | `{"step":"conversation_saved","message":"Conversation turn saved"}` | Show conversation history persistence succeeded. |
| `done` | `{}` | Mark the turn complete and stop the loading indicator. |
| `error` | `{"message":"..."}` | Stop loading, preserve any partial answer, and offer Retry. This may occur after HTTP 200 because the stream has already started. |

Every `status` event includes `requestId`, `elapsedMs`, and `eventIntervalMs`. `durationMs` is
present only when the producing task measured its own duration; it is not inferred from event
spacing and is not a provider billing metric. Use `requestId` to find the corresponding saved
trace. `done` means the answer and trace have both been saved.

After file selection, chunk retrieval runs ES keyword matching and, when `EMBEDDING` is configured,
also runs vector similarity search. It merges both ranked lists, removes duplicate chunks, and
returns a bounded set of candidates for answer-context processing; the final `sources` list contains
at most `topK` passages. In `REVIEWED` mode, the relevance check receives summaries of selected files
as context, so it can recognize a passage that describes a selected subject without repeating
its name; it still rejects passages that clearly concern a conflicting entity or cannot help
answer the question. Normal vector-only hits below the configured raw ES score threshold (default
`0.8`) are excluded before RRF. If low-score fallback is explicitly enabled, `DIRECT` mode may retain
up to the configured number of score-eligible, authorized, current-version candidates only when
normal fusion is empty and keyword retrieval completed with no hits. These candidates are marked
unverified; score is not a relevance guarantee. This is a heuristic on the score returned by the
configured ES vector query; the live index mapping must be checked in the deployed environment.
Keyword matching can find exact names even when semantic
similarity ranks them poorly. The keyword query is ES `match`, so it is tokenized full-text
matching, not a byte-for-byte exact filter. Without `EMBEDDING`, the keyword results are used
alone. Retrieval failures produce `error`; they are not treated as zero matches.
In `REVIEWED`, the `sources` event contains only passages accepted by the relevance check. In
`DIRECT`, it contains authorized original candidates that passed source/context checks; any recovered
ones carry `retrievalStatus: VECTOR_FALLBACK` in the trace mapping and remain unverified. Automatic `GENERAL`
or `HISTORY`, and explicit `CHAT` or `GENERAL`, skip file-level and chunk-level retrieval statuses.

### Backend console logs and trace diagnostics

The backend writes chat progress to both the application console and a rolling log file. By
default, the file is `<application working directory>/logs/rag-lab.log`; set `RAG_LOG_FILE` to
choose another path. The default rotation limit is 10 MB per file, seven archived files, and 100 MB
total (`RAG_LOG_MAX_FILE_SIZE`, `RAG_LOG_MAX_HISTORY`, `RAG_LOG_TOTAL_SIZE_CAP`). The `logs/`
directory is ignored by Git. The active `requestId` is also attached to downstream model and
Elasticsearch log lines, so a request can be followed across layers. Each progress line includes
`requestId`, step, elapsed and stage duration, provisional/final route, route reason, the
summary-search decision and its reason, history counts, summary/Chunk counts, candidate document
IDs, candidate acceptance/rejection reasons, selected Chunk references, evidence status, and
expansion count. Model-call logs include provider/model, operation, HTTP status or exception type,
root exception type, result counts, and elapsed time. Failure logs include the last active step and
time spent in that step as `stageDurationMs`, so an error such as
`History check failed` can be tied to the model call that failed. The same request ID is present in
the SSE events and saved trace.

Logs omit question text, conversation contents, document summaries, Chunk text, credentials, and
API keys. The SSE `requestId` matches the console lines and saved trace. Token usage is not logged
because current routing and assessment calls do not consistently expose usage metadata.

Because the endpoint is a **POST with bearer authorization**, use `fetch()` and parse its
response body as SSE. Browser `EventSource` cannot directly send this JSON POST request. Decode
chunks with a streaming `TextDecoder`, buffer incomplete lines/events across chunks, parse each
`data:` JSON value, and dispatch by the `event:` name. Cancel the reader when the user cancels
the turn. A new question starts a new request; completed turns are saved by the backend.

```javascript
const controller = new AbortController(); // Keep this for the Cancel button.
const response = await fetch("/api/chat/ask/stream", {
  method: "POST",
  headers: { Authorization: `Bearer ${accessToken}`, "Content-Type": "application/json" },
  body: JSON.stringify({ question, conversationId: activeConversationId }),
  signal: controller.signal,
});
if (!response.ok) throw new Error((await response.json()).error ?? "Chat failed");
const reader = response.body.getReader();
const decoder = new TextDecoder();
let pending = "";
while (true) {
  const { value, done } = await reader.read();
  if (done) break;
  pending += decoder.decode(value, { stream: true });
  const frames = pending.split(/\r?\n\r?\n/);
  pending = frames.pop();
  for (const frame of frames) {
    const event = frame.match(/^event: (.+)$/m)?.[1];
    const raw = frame.match(/^data: (.+)$/m)?.[1];
    if (!event || !raw) continue;
    const data = JSON.parse(raw);
    if (event === "status") showProgress(data.step, data.message);
    if (event === "sources") showCandidateSources(data);
    if (event === "token") appendAnswer(data.text);
    if (event === "error") throw new Error(data.message);
    if (event === "done") finishAnswer();
  }
}
// To cancel: controller.abort(). Handle AbortError without showing a failure toast.
```

```shell
curl -N -X POST http://localhost:8080/api/chat/ask/stream \
  -H 'Authorization: Bearer session-token' -H 'Content-Type: application/json' \
  -d '{"question":"请总结李二龙的简历","conversationId":"df6a1786-54c1-4dd5-849e-5c362997a26e"}'
```

## Document Passage Search API

### Where the frontend uses it

This endpoint searches the **content of indexed documents**. With an enabled `EMBEDDING` model,
it embeds the query and runs vector similarity search; otherwise it uses keyword matching.
It is useful in these frontend flows:

| Frontend location | When to call | Parameters | What to show |
| --- | --- | --- | --- |
| Knowledge-base content search | The user submits a keyword or phrase. | `query`; omit `documentId`. | Matching passages from the caller's readable documents, grouped or labeled by `fileName`, with source locations. |
| Search within a document | The user searches while viewing one document's metadata or details. | `query` and that document's `documentId`. | Only passages from that logical document. |
| Search result pagination | The user selects another results page. | Keep the same `query`, `documentId`, and `size`; change `page`. | Replace the result list and update the page controls. |

This is a **passage search**, not the document-list filename filter. `GET /api/documents?document=...`
filters document names; `GET /api/search?query=...` matches chunk text. Call this endpoint after
the user submits a non-blank search, and reset `page` to `0` when the query or document filter
changes. An application may debounce an interactive search box, but should avoid requesting every
intermediate keystroke. Upload, indexing, document listing, and metadata views do not need to
call this endpoint unless they offer a passage-search action.

This endpoint returns evidence only. It does not generate an answer. A question-answering UI
should call `POST /api/chat/ask`; this endpoint can support a separate "find source passages"
view. There is currently no endpoint
that downloads an indexed source file or opens it at a page number, so the frontend should display
source locations as labels unless it has its own document viewer. A `sourceUrl` from a web import
can be offered as an external link.

### Request

When `EMBEDDING` is configured, this endpoint calls the configured model once for the query
and searches indexed chunk vectors with the same model identity. New document and web-page
ingestions call that model once per chunk and store each vector in Elasticsearch. A disabled or
unassigned `EMBEDDING` connection leaves the existing keyword behavior in place. Existing
documents indexed before this feature have no vectors: re-index them to include them in semantic
results. Changing the embedding model also requires re-indexing documents; vectors from a
different model are filtered out. The vector dimension is inferred from the first indexed
vector, so changing to a model with another dimension requires a new Elasticsearch index.

Results include complete chunk text and source references. The optional `documentId` filter is an exact
logical document ID, such as one returned by `GET /api/documents` or an indexing response. The
request has no body; URL-encode query parameters and send the login token in the `Authorization`
header.

```http
GET /api/search?query=access%20policy&documentId=company-handbook&page=0&size=20
Authorization: Bearer <accessToken>
```

| Query parameter | Required | Default | Frontend use and constraints |
| --- | --- | --- | --- |
| `query` | Yes | None | The user's search text; non-blank, at most 500 characters after trimming. |
| `documentId` | No | All readable documents | Pass the selected document's exact ID for within-document search; at most 200 characters after trimming. Omit the parameter when no document is selected; do not send an empty string. An unauthorized existing ID returns `403`. |
| `page` | No | `0` | Zero-based page index, non-negative. Start at `0`, not `1`. |
| `size` | No | `20` | Number of hits per page, from `1` to `100`. The requested page must fit within the first 10,000 results: `(page + 1) * size <= 10000`. |
| `filter.<field>` | No | None | Optional exact business Metadata filter, e.g. `filter.project_name=Ledger`. Only keys configured in `RAG_METADATA_FILTERABLE_FIELDS` are applied. Filters combine with document and embedding-model constraints. |

For example, `GET /api/search?query=idempotency&filter.system_name=Payment%20Gateway` applies an
exact `system_name` filter when that field is registered in `RAG_METADATA_FILTERABLE_FIELDS`.
Unknown filter keys are ignored and never become ES mappings. With no business filter, keyword
and vector search keep their existing behavior. A filter narrows the candidate set; it does not
guarantee that Top-K contains every related passage.

Example frontend request using the token returned by `POST /api/auth/login`:

```javascript
const query = searchText.trim();
if (!query) return; // Keep the search action disabled for empty input.
const params = new URLSearchParams({ query, page: String(page), size: "20" });
if (selectedDocumentId) params.set("documentId", selectedDocumentId);

const response = await fetch(`/api/search?${params}`, {
  headers: { Authorization: `Bearer ${accessToken}` },
});
const data = await response.json();
if (response.status === 401) {
  // Start the application's login flow before retrying.
  return;
}
if (!response.ok) throw new Error(data.error ?? "Search failed");
// data.items contains the passages for the requested page.
```

`URLSearchParams` handles spaces, Chinese text, and other characters in `query`. Reuse the same
bearer token as the other protected APIs. The endpoint uses `GET`, so do not send a JSON body.

### Success response and rendering

Status: `200 OK`

```json
{
  "items": [
    {
      "documentId": "company-handbook",
      "ingestionId": "ing-5ee39f20",
      "fileName": "handbook.pdf",
      "documentType": "PDF",
      "chunkIndex": 4,
      "content": "The access policy applies to all staff.",
      "startOffset": 1200,
      "endOffset": 1239,
      "sourceReferences": [
        {"pageNumber": 3, "slideNumber": null, "sheetName": null,
         "sectionTitle": null, "elementType": "PAGE", "sourceUrl": null,
         "sourceTitle": null, "webPageNumber": null}
      ],
      "score": 2.5
    }
  ],
  "page": 0,
  "size": 20,
  "totalElements": 1,
  "totalPages": 1
}
```

Results are ordered by Elasticsearch relevance score (vector similarity when embeddings are
configured, keyword relevance otherwise). Render each `items[]` entry as one result
card or row:

| Response field | Suggested frontend use |
| --- | --- |
| `fileName`, `documentType` | Identify the source document. Several hits may have the same document. |
| `content` | Display the matching passage. It is the full chunk text, not a highlighted snippet; render it as text rather than HTML. |
| `sourceReferences` | Show available page, slide, sheet, section, or web URL information beside the passage. Fields may be `null`, and one chunk may have multiple references. |
| `documentId`, `ingestionId`, `chunkIndex` | Stable identifiers for a result within one indexed generation. Use `documentId` to open existing document metadata through `GET /api/documents/{documentId}` if needed. |
| `startOffset`, `endOffset` | Zero-based half-open offsets in normalized source text. Useful for a viewer that can position itself in the text; they are not page numbers. |
| `score` | Elasticsearch relevance score. The API already orders results by it; do not display it as a confidence percentage or compare it across different searches. |
| `page`, `size`, `totalElements`, `totalPages` | Drive pagination controls. Show the next page only when `page + 1 < totalPages` and the next request stays within the 10,000-result limit. |

For PDF, use `sourceReferences[].pageNumber`; for PowerPoint, use `slideNumber`; for Excel, use
`sheetName`; for web imports, use `sourceUrl`, `sourceTitle`, and `webPageNumber` when present.
`sectionTitle` can provide additional context. Only show fields that have values. A hit may have
multiple source references, so avoid assuming `sourceReferences[0]` is the only location.

No matches still returns `200 OK`, for example:

```json
{
  "items": [],
  "page": 0,
  "size": 20,
  "totalElements": 0,
  "totalPages": 0
}
```

Show an empty-results message for this response, not an error. A document must be successfully
indexed before its passages can appear in search.

### Error handling

| Status | When it happens | Frontend handling |
| --- | --- | --- |
| `400 Bad Request` | Blank or overlong `query`, invalid `page` or `size`, overlong `documentId`, or a page beyond the 10,000-result window. | Keep the entered text, show `error`, and let the user correct the search or return to an earlier page. |
| `401 Unauthorized` | Missing, invalid, expired, or disabled-user bearer session. | Send the user through the application's login flow. |
| `403 Forbidden` | The selected document exists but the caller lacks read access. | Refresh readable libraries and document choices; do not retry the same scope automatically. |
| `404 Not Found` | The selected document does not exist. | Refresh the document list and clear the stale selection. |
| `502 Bad Gateway` | The embedding provider or Elasticsearch could not complete the search. | Show a temporary search failure and allow retry. Do not present it as zero matches. |

Examples of the common error response are `{"error":"query must not be blank"}` for `400`,
`{"error":"Authentication is required"}` for `401`, and
`{"error":"The search index could not be queried"}` for `502`.

When embedding generation or Elasticsearch vector search fails, the endpoint returns `502`
with `{"error":"..."}`. The frontend should offer retry and should not show the failure as an
empty result. Cloudflare Workers AI, OpenAI, and Alibaba Cloud Model Studio compatible
embedding endpoints are currently supported for inference.

```shell
curl -G http://localhost:8080/api/search \
  -H 'Authorization: Bearer session-token' \
  --data-urlencode 'query=access policy' \
  --data-urlencode 'documentId=company-handbook'
```

### Test document retrieval without generating an answer

`POST /api/search/test` accepts JSON and a bearer token. It runs the document retrieval path
without writing a conversation or generating a final answer. Use this for an authorized search
test page. The same current read policy and scope rules as chat apply.

```json
{"question":"What is the access policy?","knowledgeBaseId":"22222222-2222-4222-8222-222222222222","documentId":null,"documentIds":null,"topK":5,"assessEvidence":false}
```

| Field | Required | Default | Constraint |
| --- | --- | --- | --- |
| `question` | Yes | None | Nonblank, at most 2000 characters after trimming. |
| `knowledgeBaseId` | No | All readable bases | Same scope rules as chat. |
| `documentId` | No | All readable documents | Exact document ID; if `documentIds` is also sent, it must be included. |
| `documentIds` | No | All readable documents | List of document IDs within the selected base, if any; same validation as chat. |
| `topK` | No | Server default | Integer from 1 to 10. |
| `assessEvidence` | No | `false` | When true, also runs evidence assessment. |

Status: `200 OK`. The response contains `question`, `retrievalQuestion`, `rewritten`,
`knowledgeBaseId`, `effectiveDocumentIds`, `evidenceAssessmentExecuted`,
`evidenceSufficiency`, `expansionCount`, `outcome`, `stages`, `selectedDocuments`, `rankings`,
`candidates`, and `sources`. `outcome` is `MATCHED`, `NO_MATCH`, `EVIDENCE_NOT_ACCEPTED`, or
`TECHNICAL_FAILURE`; `evidenceSufficiency` is `NOT_EXECUTED` when assessment did not run.
`stages` contains progress maps with a `step` field; `rankings` contains per-document retrieval
rankings; `candidates` are retrieved chunks and `sources` are accepted chunks. Chunk objects use
the passage-search result schema above. Arrays may be empty.

| Result field | Shape and frontend use |
| --- | --- |
| `effectiveDocumentIds` | Array of document IDs after applying the caller's read grants and explicit selectors; show the actual tested scope. |
| `selectedDocuments[]` | Profile with `documentId`, `documentVersion`, `fileName`, `summary`, `metadataDescription`, `summaryStatus`, `summaryCoverage`, `score`. |
| `rankings[]` | One retrieval pass and document: `pass`, `documentId`, `lexical`, `vector`, `fused`, `vectorStatus`, `fusionStatus`. Each ranking item has `hit`, one-based `rank`, `score`, `scoreType`, and `includedInFusion`. |
| `candidates[]`, `sources[]` | Passage objects with `documentId`, `ingestionId`, `fileName`, `documentType`, `chunkIndex`, `content`, `startOffset`, `endOffset`, `sourceReferences`, `score`. Render as text, not HTML. |
| `stages[]` | Progress objects; use `step` for a stable event key and show `message` when present. Other fields vary by step. |

Invalid input returns `400`; nonexistent selected IDs return `404`; unauthorized existing IDs
return `403`; an invalid bearer token returns `401`. Provider or search-index failures may return
`502` or `503` according to the failing dependency. Do not interpret these errors as `NO_MATCH`.

```shell
curl -X POST http://localhost:8080/api/search/test \
  -H 'Authorization: Bearer session-token' -H 'Content-Type: application/json' \
  -d '{"question":"What is the access policy?","topK":5,"assessEvidence":false}'
```

## Chunking Behavior

Chunking is deterministic for identical normalized content and settings. When content exceeds
`maxCharacters`, the chunker searches the latter half of the available range and selects the latest
suitable boundary in this order:

1. Paragraph boundary.
2. Line boundary.
3. Sentence-ending punctuation.
4. Whitespace.
5. Hard character limit.

Leading and trailing whitespace at chunk boundaries is excluded. Natural-boundary trimming may make
the effective overlap smaller than `overlapCharacters`.

## Change Policy

Every endpoint change must update this document in the same commit. Each endpoint entry must include
its purpose, method, path, authentication, request schema, constraints, success response, error
statuses, and at least one executable example where practical.
