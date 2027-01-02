# Short-Video Platform — Local macOS Build

Milestone 1 of the implementation brief: foundation, account module, session
transport, and the media-gateway route skeleton. Upload, transcoding and playback
are Milestone 2.

The authoritative spec is `short-video-platform-final-implementation-brief-FINAL.md`
in this folder. Where this README and the brief disagree, the brief wins.

---

## Status of this scaffold

**Read this before your first build.** This code was written in a sandbox with no
access to Maven Central, so **the Java side has never been compiled**. The web
client *was* installed, typechecked and built successfully. Expect to fix a small
number of dependency or API mismatches on first `mvn install` — most likely
candidates are the pinned versions in the root `pom.xml` and the jjwt
0.12.x builder API in `JwtService`.

Docker image tags in `infrastructure/docker-compose.yml` are pinned but also
unverified. On first `compose pull`, confirm each resolves for **linux/arm64**
(Apple Silicon) and replace the tag with a digest once it works.

---

## Prerequisites

```bash
brew install openjdk@21 maven ffmpeg node jq k6
brew install --cask docker
```

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
export PATH="$JAVA_HOME/bin:$PATH"
```

Add those two lines to `~/.zshrc`, then `source ~/.zshrc`. Confirm with
`java -version` — the build is pinned to Java 21 (`maven.compiler.release` in
the root `pom.xml`) and will refuse to build on anything else.

---

## First run

```bash
cp .env.example .env

# 1. Dependencies
docker compose --env-file .env -f infrastructure/docker-compose.yml up -d
docker compose --env-file .env -f infrastructure/docker-compose.yml ps

# 2. Backend (runs on the host, not in Compose)
mvn -pl backend/app -am spring-boot:run

# 3. Media worker, in a second terminal
mvn -pl media-worker -am spring-boot:run
#    ...or in a container instead (needs the dependencies above; do not run both, they share port 8090):
#    docker compose --env-file .env -f infrastructure/docker-compose.yml --profile worker up -d --build media-worker
#    WORKER_MAX_CONCURRENT_JOBS (default 2) is how many transcodes run at once; raise it with CPU and
#    memory to match, since each ffmpeg uses every core it gets.

# 4. Web client, in a third
cd web && npm install && npm run dev
```

Then open <http://localhost:5173>. Register, log in, and press **Probe /media**.

| Service | URL |
| --- | --- |
| Web client | http://localhost:5173 |
| Backend | http://localhost:8080 |
| Swagger UI | http://localhost:8080/swagger-ui.html |
| Kafka UI | http://localhost:8081 |
| MinIO console | http://localhost:9001 |
| Prometheus | http://localhost:9090 |
| Grafana | http://localhost:3000 (admin/admin) |

---

## Verifying Milestone 1

The brief's acceptance criteria, and how to check each one.

**Dependencies healthy.** `docker compose ... ps` shows every service healthy and
`sv-minio-init` exited 0. Rerunning `up -d` is a no-op — `mc mb --ignore-existing`.

**Both processes reach Kafka through the HOST listener.**

```bash
curl -s localhost:8080/actuator/health/readiness | jq '.components.kafka'
```

Kafka advertises two listeners: containers use `kafka:9092`, host processes use
`localhost:29092`. If this is DOWN while Kafka UI works, you are pointing the
backend at the internal listener.

**Kafka requires a login (optional).** The default stack is plaintext, bound to loopback.
An authenticated variant (SASL/SCRAM over TLS, one principal per process, deny by default) is
an override file; the default stack and CI are unaffected:

```bash
infrastructure/kafka/secure/gen-secrets.sh        # once: throwaway CA, broker cert, random passwords
docker compose --env-file .env --env-file infrastructure/kafka/secure/generated/secrets.env \
  -f infrastructure/docker-compose.yml -f infrastructure/docker-compose.secure.yml up -d
infrastructure/kafka/secure/verify.sh             # 18 checks: who may do what, and who may not
set -a; . infrastructure/kafka/secure/generated/client-backend.env; set +a   # then start the backend
```

The worker takes `client-worker.env` instead. Design, ACL matrix and what changes for
production: [docs/adr/0001-kafka-authentication-and-acls.md](docs/adr/0001-kafka-authentication-and-acls.md).

**The bucket is private.** This is the one to actually run, because a public
bucket silently voids the whole authorization model (Rule 18):

```bash
curl -s -o /dev/null -w '%{http_code}\n' \
  http://localhost:9000/short-video/processed/probe.m3u8
```

Expect `403`. A `404` means the bucket is anonymously listable and something
added a public policy — `infrastructure/minio/init.sh` asserts against this at
startup, so check what changed there.

**Flyway against an empty database.** Drop the volume and restart:

```bash
docker compose --env-file .env -f infrastructure/docker-compose.yml down -v
```

**Registration stores a BCrypt hash; login sets an HttpOnly cookie.**

```bash
curl -i -X POST localhost:8080/api/v1/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"email":"creator@example.com","password":"correct-horse-battery"}'
```

Look for `Set-Cookie: sv_session=...; HttpOnly; SameSite=Lax; Path=/`.

**Media accepts the cookie and refuses the header.** This is Rule 17 and the
easiest thing to get subtly wrong:

```bash
TOKEN=... # from the login response body

# Bearer header: 401. hls.js cannot send headers, so this path must not exist.
curl -s -o /dev/null -w '%{http_code}\n' \
  -H "Authorization: Bearer $TOKEN" \
  localhost:8080/media/videos/3f2504e0-4f89-41d3-9a0c-0305e82c3301/1/master.m3u8

# Session cookie: 501 — authenticated, path validated, delivery is Milestone 2.
curl -s -o /dev/null -w '%{http_code}\n' \
  --cookie "sv_session=$TOKEN" \
  localhost:8080/media/videos/3f2504e0-4f89-41d3-9a0c-0305e82c3301/1/master.m3u8
```

**Tests.**

```bash
mvn test        # unit tests, no Docker needed
mvn install     # includes the Testcontainers integration tests
```

The integration tests start their own PostgreSQL and Redis through
Testcontainers; they do not touch your Compose stack.

**If Testcontainers cannot reach Docker.** Testcontainers needs the Docker
*API*, which is not always available even where the `docker` CLI works — a
misbehaving Docker Desktop can answer the CLI while erroring on the daemon
socket, and CI often supplies a database as a service container with no Docker
socket inside the job. The suites that need only PostgreSQL and Redis accept
existing ones instead:

```bash
TEST_POSTGRES_URL=jdbc:postgresql://localhost:5432/short_video_test \
TEST_POSTGRES_USER=short_video_app TEST_POSTGRES_PASSWORD=short_video_app \
TEST_REDIS_HOST=localhost TEST_REDIS_PORT=6379 \
  mvn -pl backend/app test -Dtest='AccountFlowIT,AuthorizationIT,SessionLifecycleIT'
```

Point those at a scratch database and Redis, never working ones — Flyway migrates
whatever database it is given, and the tests write and delete freely:

```bash
docker exec sv-postgres psql -U postgres -c 'CREATE DATABASE short_video_test OWNER short_video_app;'
```

`ModerationPublicationFlowIT`, `ResilienceIT` and `UploadTranscodeFlowIT` also
need Kafka and MinIO, and stay on Testcontainers — disposable infrastructure is
the point for those.

---

## Layout

```text
.
├── backend/
│   ├── app/                  Spring Boot entry point, security, health, Kafka/MinIO config
│   ├── modules/
│   │   ├── account/          Registration, login, suspension. Owns the account schema.
│   │   └── playback/         Media gateway route + path validation
│   └── shared/
│       ├── events/           Versioned event envelope, topic and type constants
│       ├── outbox/           Transactional outbox, claim/lease relay, platform schema
│       ├── inbox/            Durable consumer dedupe
│       ├── security/         JWT issue/parse, session cookies, auth filter
│       └── observability/    Request and correlation IDs
├── media-worker/             Separate FFmpeg process. No database, by design.
├── web/                      React + Vite client (single-origin proxy)
├── contracts/openapi/        API contracts
├── infrastructure/           Compose stack, MinIO and Postgres init
└── docs/
```

---

## Design decisions worth knowing before you edit

**The media gateway returns 501, on purpose.** The route, cookie authentication
and path validation are real; byte delivery is not. Until the authority order in
brief section 8 exists — Redis deny, then durable PostgreSQL revocation, then a
durable eligibility allow — there is no safe way to serve a byte. An endpoint
that streamed media before those checks existed would be precisely the failure
the design prevents.

**Media authenticates from cookies only.** `JwtAuthenticationFilter` ignores
`Authorization` on `/media` even when present. That is deliberate: accepting a
header there would let tests pass through a path the browser can never use.

**The Vite proxy is load-bearing.** `SameSite=Lax` cookies are not sent on
cross-origin subresource requests, and an HLS segment request is exactly that.
The proxy makes the browser see one origin. Permissive CORS with credentials is
not an acceptable substitute.

**The media worker has no database and no outbox.** It cannot join a transaction,
so it emits results as commands (`media.results.v1`), and the Video module
applies them through its inbox and owns the `READY` transition. That is Rule 16,
and it is why the worker is the only Kafka producer here without an outbox.

**`ProcessRunner` drains both pipes.** FFmpeg writes progress to stderr
continuously; an undrained pipe fills, the child blocks forever, and no
exit-based timeout ever fires. `ProcessRunnerTest` floods 100k stderr lines to
keep that regression out.

**`mc anonymous set` must never appear in `infrastructure/minio/init.sh`.** The
file says so at the top, and the script asserts the bucket is private on every
start.

---

## Not implemented yet (and shouldn't be)

Moderation, publication, feed, social, appeals, search, notifications — these are
Milestones 3 through 7. `notification.events.v1` is deliberately not created
until its consumer exists (Rule 1). OpenSearch is not in the Compose stack until
Milestone 7.

Idempotency keys are specified in brief section 12.2 but not enforced yet:
Milestone 1 has no mutation that needs them. They land with upload completion in
Milestone 2.

---

## Milestone 2, in order

1. Upload module and presigned MinIO uploads; video draft created in the same
   transaction as the upload session, returning `uploadId` and `videoId`.
2. `processingVersion` assignment and the `media.jobs.v1` command.
3. Real transcoding in the worker on top of `ProcessRunner`, writing to
   `processing-temp/{jobId}/` and promoting only after validation.
4. Video module consuming `media.results.v1` through the inbox; `READY` + durability.
5. Eligibility projector rows for video and account.
6. Owner-preview playback sessions and range-aware bounded streaming, replacing
   the 501.

---

## Signed-out viewing

Public content is readable without an account: the feed, a shared video link, a
creator page, search, and playback of published videos. Participating is not —
liking, commenting, following, saving, reporting, viewing your inbox and
uploading all require a session, and the client asks for one at the moment you
try rather than at the door.

The media gateway never became a bearer-token surface to make this work. A
playback cookie is still not sufficient on its own: the caller must also prove
they are the viewer it was minted for. For a signed-in viewer that proof is the
session; for a signed-out one it is `sv_device`, an HttpOnly cookie holding a
signed, opaque browser id. A device identity is accepted only for `PUBLIC`
playback — the owner-preview and moderator-preview modes gate on who the viewer
*is*, and a browser is not a person.

`AuthorizationIT` pins both halves: `publicContentIsReadableWithoutASession`,
and `writesStillRequireASessionWhenReadsDoNot` over six write endpoints plus
`mediaStillRefusesARequestWithNoPlaybackCookie`.

---

## Usernames

Accounts have a real unique handle (`@dat_vo`), unique case-insensitively,
validated by `Handles` and searchable. The V29 migration backfills existing
accounts with the same id-derived string the client used to fabricate, so nobody's
apparent handle changed on the day it shipped.

---

## Automated moderation

`ModerationScreener` runs before an upload reaches the human queue.
`ReputationScreener` is the implementation that ships, and it is worth being
precise about what it is: it never looks at a frame of video. It has the
uploader's text and their record of human decisions, and it answers one narrow
question — is this boring enough to let through without a person?

Every signal can only push *towards* review. There is no `AUTO_REJECT` in
`ScreeningVerdict` and no threshold that produces one, so the worst outcome is a
moderator looking at something unnecessarily. Turn it off entirely with
`shortvideo.moderation.auto-approve-enabled=false`, which restores exactly the
previous behaviour.

### Who reviews what

`PENDING` is not the same as "a person has to look at this". The screener returns
one of three verdicts, and only the first two skip or advance the human queue:

| Verdict | Meaning | What happens |
| --- | --- | --- |
| `AUTO_APPROVE` | Trusted creator, nothing flagged | Approved as `SYSTEM_ACTOR`; never queued |
| `REFER_TO_HUMAN` | A signal pointed at the content (flagged text, links, a prior rejection) | Queued for review immediately (`RISK`) |
| `HOLD_UNTIL_PUBLISH` | Nothing wrong, but no track record yet | Depends on `shortvideo.moderation.queue-mode` |

`queue-mode` is `ALL` (the default, and exactly the behaviour before this existed:
a held upload is queued straight away as `UPLOAD`) or `INTENT_GATED` (a held upload
stays out of the queue until its owner asks to publish). In `INTENT_GATED` the owner's
publish request reaches moderation through the `video.publication.pending` event
Publication already emits; no new event or topic is involved.

Anything uncertain is queued at once in either mode: the auto-approve switch off, no
metadata yet, a screener that threw. Playback is denied while a record is `PENDING`
whether it is queued or held (Rule 9), so holding can delay a publish but never
allow one. Queueing changes no business state: it sets `queued_at` and `queue_reason`
without touching the aggregate version or emitting an event.

If `video.publication.pending` is dead-lettered, `HeldReviewReconciliationJob` queues
the held video within a sweep (every `shortvideo.reconciliation.interval`, 5 minutes),
so the owner's request is not lost. Switching back from `INTENT_GATED` to `ALL` does
not queue records that are already held; they enter the queue when their owner asks
to publish, or never if they do not.

A video that is removed (deleted by its owner or taken down) is closed out of the queue
and the held sweep by `VideoRemovedListener`, so reviewers do not open videos that can
never play. Approving a decided video, or repeating the same rejection, does nothing; two
admins deciding at once get a 409 for the loser.

Metrics: `moderation.auto_approved`, `moderation.held`, `moderation.queue.entered{reason}`,
`moderation.queue.closed`, `moderation.queue.oldest.age` (seconds the longest-waiting queued
video has waited), `moderation.review.repaired`, `moderation.review.repair_failed`.

---

## Deploying the web client

The client now has real URLs (`/video/<id>`, `/creator/<id>`), so whatever serves
`web/dist` **must fall back to `index.html` for unknown paths**. Vite's dev server
and `vite preview` already do; a plain static host does not, and a shared video
link will 404 without it. Nginx:

```
location / {
  try_files $uri $uri/ /index.html;
}
```

---

## Tests

```bash
# Backend: unit tests, then Testcontainers integration tests
mvn verify

# Clients
cd web && npm ci && npm run lint && npm run build && npm test
cd admin-web && npm ci && npm run lint && npm run build
```

`mvn verify` runs both tiers. The `*IT` classes were previously run by **nothing**:
surefire's default includes cover `*Test` but not `*IT`, and no failsafe plugin was
declared, so `mvn test` and `mvn verify` both skipped them silently and they only
ever ran when invoked by name. Failsafe is now bound in `backend/app/pom.xml`.

### Known issue: Kafka containers on Docker Engine 29

Three suites — `UploadTranscodeFlowIT`, `ModerationPublicationFlowIT` and
`ResilienceIT` — start a `apache/kafka:3.9.0` container, and that container exits
during startup under Testcontainers on Docker Desktop 4.57 / Engine 29.1.3. The
image itself is fine (it boots normally when run by hand with an equivalent
config), so this is a Testcontainers/Kafka-module incompatibility rather than a
problem with the tests or the application. **Verified as pre-existing**: the same
failure reproduces on an untouched checkout of the prior commit.

The other three suites — `AccountFlowIT`, `AuthorizationIT`, `SessionLifecycleIT`,
35 assertions between them — pass against real Postgres, Redis and MinIO.

Testcontainers itself is pinned to 1.21.4 in the root `pom.xml`, above the 1.21.0
that Spring Boot 3.5.0's BOM selects: Docker Engine 29 reports `MinAPIVersion`
1.44 and the docker-java bundled with 1.21.0 negotiates below it, so *every*
container test failed with "Could not find a valid Docker environment". Note that
the override is an imported BOM, not a `<testcontainers.version>` property — a
property only reaches a BOM that is the project's actual `<parent>`, never one
that is imported.
