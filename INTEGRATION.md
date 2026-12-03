# SOS service: integration contract

For the mobile team, the internal gateway/SSO team and anyone consuming SOS events. This replaces the old WebSocket guide and `api-tests.http`, which described headers the service no longer reads.

Written from the code on 2026-10-04 (controllers, DTOs, security, Kafka and STOMP classes). Where a behaviour is a known limitation it is listed in [Known gaps](#known-gaps) instead of being hidden.

## 1. Identity: how to call the service

The service does **not** validate tokens. The internal gateway verifies the caller and forwards two JSON headers; SOS trusts them.

| Header | Sent for | Shape |
|---|---|---|
| `user-context` | the customer app | `{"user":{"uuid":"<uuid>","role":"USER","otpVerify":true,"profileVerify":true,"tokenStatus":"success","isLogout":false}}` |
| `mechanic-context` | the mechanic app | `{"mechanic":{"uuid":"<uuid>","role":"MECHANIC","otpVerify":true,"profileVerify":true,"tokenStatus":"success","isLogout":false}}` |
| `service-code` | every call through the gateway | `autofik-costumer` / `autofik-mechanic`. The gateway requires it from the app (2026-10-22) and passes it on; SOS only logs it |
| `x-forwarded-for`, `user-agent` | optional | logs only |

Rules (`MicroserviceTokenSdk`, `CallerRole`):
- **`X-User-Id` / `X-Mechanic-Id` are ignored.** Sending only those gives 401.
- `deviceId` is optional and may be omitted by the gateway. Unknown JSON fields (`userId`, `userStatus`, `mechanicId`, `status`, `profile.gender`, `profile.dob`, `vehicles[].isActive`, etc.) are ignored so the gateway can add fields.
- **`uuid` is the caller principal and body-match key**, not the short `userId` / `mechanicId`.
- `user-context` may also carry the driver's SSO profile: `phoneNumber`, `profile.username`, `profile.profileImage` (https URL), and `vehicles[]` (`id`, `carBrand`, `carModel`, `carModelYear`, `fuelType`, `licensePlate`, `image`). Bounds: name 100, phone 20, image URL 500, vehicle id 64, other vehicle fields 50, at most 20 vehicles; a value over its bound is skipped, never a reason to refuse the request.
- `mechanic-context` may also carry the mechanic's SSO profile (`profile.fullName`, `profile.email`, `profile.profileImage`, `phoneNumber`, `mechanicType`, `skillService.skillTag`, `skillService.serviceRadiusKm`, numeric or string `avgRate`); `{"data":{"mechanic":{...}}}` is also accepted.
- Roles: `USER`, `CUSTOM`, `CUSTOMER` are a driver; `MECHANIC`, `GARAGE` are a mechanic. Any other role gives 403. A `mechanic-context` that names a driver role gives 403.
- `otpVerify`, `profileVerify`, `isLogout` and `tokenStatus` are **not checked by SOS**. The internal gateway verifies the token and refuses an unverified, logged-out or expired caller before forwarding, so SOS does not repeat it. Sending them is fine; they are ignored.
- Both headers present with different uuids gives 401 "Conflicting identity".
- Malformed JSON, or a non-UUID `uuid`, is treated as no identity: 401.
- **Request bodies still carry `userId` / `mechanicId` and they must equal the header uuid** (otherwise 403). They are required (`@NotNull`) until the contract is relaxed.

**Security note for the gateway team:** the headers are unsigned. The gateway must strip any client-supplied `user-context` / `mechanic-context` and the SOS port must be reachable only from the gateway network. As a second layer, set `SOS_GATEWAY_SECRET`: SOS then answers 401 "Missing or invalid gateway credential" to any request without the same value in the `X-Edge-Auth` header (`SOS_GATEWAY_HEADER` renames it). `/`, `/healthy` and `/actuator/**` stay open; the WebSocket upgrade needs the header too. Blank turns the check off.

## 2. Conventions

- Base path `/api/v1`. JSON in and out. Multipart for media.
- Ids are UUIDs. Coordinates are WGS-84; **Cambodia only**: latitude 10.41–14.69, longitude 102.5–107.63 (400 outside).
- Error body, every error including auth:

```json
{"status": 409, "error": "Conflict", "message": "You already have an active SOS request",
 "timestamp": "Oct 4 2026, 10:05:00 AM", "details": {"field": "message"}}
```
`details` appears only for validation errors (400).

| Status | Meaning |
|---|---|
| 400 | validation, bad enum/UUID/JSON, bad parameter |
| 401 | no usable identity, logged out or expired session |
| 403 | wrong role, unverified profile, not your resource |
| 404 | not found, or not visible to you |
| 405 / 406 / 415 | method, accept header, media type |
| 409 | invalid state (wrong transition, active SOS exists, duplicate bid or feedback) |
| 429 | SOS create cooldown (default 60 s). No `Retry-After` |
| 503 | Medusa unreachable, database pool exhausted, a ticket row lock held longer than 5 s, or a statement over 15 s (the last three send `Retry-After: 5`; retry) |
| 500 | unexpected |

- **Timestamps:** every REST and WebSocket timestamp is shown in Cambodian time (+07:00) whatever zone the server runs in. REST fields keep the `MMM d yyyy, h:mm:ss a` format with no zone suffix; WebSocket frames use ISO local date-time (no offset) at +07:00; the location event and `asOf` on `GET /mechanics/{id}/location` are ISO offset date-times at `+07:00`. Kafka payloads are not converted (§7). `asOf` is the time of the read, not of the GPS fix.
- Lists that return `Page` accept `page`, `size` (default 20, not capped) and `sort`.

## 3. Status machine

`PENDING → ACCEPTED → ON_THE_WAY → ARRIVED → IN_PROGRESS → COMPLETED`; `CANCELLED` and `EXPIRED` as below.

| From | To | Who and how |
|---|---|---|
| (new) | PENDING | customer `POST /sos` |
| PENDING | ACCEPTED | customer accepts a bid (`PATCH /bids/{id}/status`) |
| PENDING | PENDING | automatic: if the bidding window (default 60 s) ends with **no bids at all**, the radius widens by 5 km (max 35) and the SOS is broadcast again, up to 3 times |
| PENDING | EXPIRED | window ends with bids but none accepted, or the automatic widening retries are used up (the customer's retry is raising a new SOS) |
| ACCEPTED | ON_THE_WAY, then ARRIVED, then IN_PROGRESS | assigned mechanic `PATCH /sos/{id}/status?toStatus=ON_THE_WAY` and later `IN_PROGRESS`. **ARRIVED is a two-step:** the mechanic `POST /sos/{id}/arrival` (within 50 m by road), the customer confirms or says "not here" with `PATCH /sos/completion`. **If the customer does not answer within 1 minute (configurable) ARRIVED is confirmed automatically.** The ticket stays ON_THE_WAY until then |
| IN_PROGRESS | COMPLETED | two steps: mechanic `POST /sos/{id}/completion`, then the customer approves with `PATCH /sos/completion`. **If the customer does not answer within 2 minutes (configurable) the request is approved automatically** and the job completes |
| any non-terminal | CANCELLED | customer `PATCH /sos/{id}/cancel` |

`COMPLETED`, `CANCELLED` and `EXPIRED` are terminal — an EXPIRED ticket is over; the customer raises a new SOS to try again. A mechanic can end a job only in one case: they are at ARRIVED, have waited 10 minutes (configurable) since ARRIVED took effect, and the customer never came: `PATCH /sos/{id}/customer-no-show` cancels the ticket and frees the mechanic. A customer may have only one active SOS (`PENDING`, `ACCEPTED`, `ON_THE_WAY`, `ARRIVED`, `IN_PROGRESS`): a second create returns 409.

## 4. REST endpoints

"Customer" means a `user-context` caller; "mechanic" means a `mechanic-context` caller. Every endpoint can also return 401, 403 and 500.

### SOS
| Method and path | Who | Request | Response | Errors |
|---|---|---|---|---|
| `POST /sos` | customer | `CreateSosRequest` | 201 `SosRequestResponse` | 400, 404 (user, vehicle or service group), 409 active SOS, 429 cooldown, 503 Medusa |
| `GET /sos?status=&page=&size=&sort=` | any | none | `Page<SosRequestResponse>` of the caller's own SOS; `size` is capped at 100 | 400, including an unknown `sort=` property (`"Unknown sort property"`) |
| `GET /sos/{sosId}` | owner, a bidder, or an eligible mechanic while bidding is open | none | `SosRequestResponse`. For the owner, while a request is waiting (a completion request while the SOS is `IN_PROGRESS`, an arrival request while it is still `ON_THE_WAY`), `pendingCompletionHistoryId` holds the `historyId` to answer and `pendingCompletionApproveBy` is the time it will be approved automatically (use it for the countdown); both are null otherwise and never shown to mechanics | 404 |
| `GET /sos/{sosId}/history` | the ticket's owner, or the mechanic whose bid is ACCEPTED on it (a mechanic who bid but was not chosen, or who released the job, gets 404) | none | list of `{fromStatus, toStatus, at, decision}`, oldest first. `at` is when the step took effect (the decision time; the proposal time while it waits); `decision` is `ACCEPTED`, `REJECTED` or `PENDING_APPROVAL`. No mechanic or customer details. **It holds the steps a mechanic drives or proposes, the bid accept, and every customer cancel** (rebuilt from the ticket, from the last confirmed status, so also `PENDING → CANCELLED`); **not an expiry or a rebroadcast**, so read the final state from the ticket's `status` | 404 |
| `GET /sos/{sosId}/nearby-mechanics` | same visibility | none | `MechanicResponse[]` | 404 |
| `PATCH /sos/{sosId}/status?toStatus=ON_THE_WAY\|IN_PROGRESS` | assigned mechanic | none | `SosRequestResponse` | 400 (ARRIVED and COMPLETED are refused here and point to their own call), 404, 409 (bad transition) |
| `POST /sos/{sosId}/arrival` | assigned mechanic | none | 201 `SosStatusHistoryResponse` (`id` is the `historyId` the customer answers). **Idempotent while a request is waiting.** The ticket stays `ON_THE_WAY` | 403, 404, 409 (not ON_THE_WAY, or over 50 m) |
| `PATCH /sos/{sosId}/customer-no-show` | assigned mechanic | none | `SosRequestResponse` (now `CANCELLED`) | 403, 404, 409 (not ARRIVED, wait not over (the message says how many minutes are left), mechanic no longer within 50 m, or turned off) |
| `POST /sos/{sosId}/completion` | assigned mechanic | `ProposeStatusChangeRequest` (`toStatus` must be `COMPLETED`) | 201 `SosStatusHistoryResponse` (`id` is the `historyId`). **Idempotent while a request is waiting:** a repeat returns the same row and sends no second push | 400, 404, 409 |
| `PATCH /sos/completion` | customer | `ApproveStatusChangeRequest`; answers a waiting completion **or arrival** request by `historyId` (`ACCEPTED` or `REJECTED`) | `SosRequestResponse` | 400 (`approvedStatus` not `ACCEPTED`/`REJECTED`), 404, 409 |
| `PATCH /sos/{sosId}/cancel` | owner | none | `SosRequestResponse` | 404, 409 |

`CreateSosRequest`: `userId`, `serviceGroupId` (Medusa id; the service derives `problemType` from it), `description` (optional, at most 1000 characters; longer is a 400), `latitude`, `longitude`, `vehicleId` (SSO's vehicle id, **a string up to 64 characters, not a UUID**, for example `"648123456789135"`), `broadcastRadiusKm` (optional, 5–20, default 15). **The customer's user and vehicle rows are created from the driver profile in `user-context`** (see §1); a driver the gateway has not yet sent a profile for gets 404.

### Bids
| Method and path | Who | Request | Response |
|---|---|---|---|
| `POST /bids` | mechanic | `{mechanicId, sosId, price}` (price at least 0.01) | 201 `BidSosResponse` |
| `GET /bids/sos/{sosId}?sortBy=NEAREST\|CHEAPEST\|TOP_RATED` | owner sees all; others only their own | | `BidSosResponse[]` |
| `GET /bids/mechanic/{mechanicId}` | the mechanic | paging | `Page<BidSosResponse>` |
| `PATCH /bids/{bidId}/status` | the SOS owner | `{userId, status: ACCEPTED\|REJECTED}` (`CANCELLED` gives 400) | `BidSosResponse` |
| `PATCH /bids/{bidId}/cancel` | the bid's mechanic, only while PENDING | | `BidSosResponse` |

Accepting a bid moves the SOS to ACCEPTED, rejects every other pending bid, and notifies the winner and the losers. A mechanic gets 409 for a second bid on the same SOS, **including after withdrawing the first**.

### Mechanics
| Method and path | Who | Notes |
|---|---|---|
| `GET /mechanics/{id}` | any caller | |
| `GET /mechanics/available?lat=&lng=&problemType=&radiusKm=` | customer | radius 5–20, default 15 |
| `GET /mechanics/{id}/skills` | any caller | the skill entries; empty means the mechanic is not dispatchable. There is no write endpoint: skill tags come from the SSO profile in `mechanic-context` (`skillService.skillTag`). **Skill tags are upper-cased and must equal the Medusa service-group `key`, or the mechanic is never dispatched** |
| `PATCH /mechanics/{id}/location?lat=&lng=&sosId=` | the mechanic | 204. `sosId` is optional and is only used if this mechanic is assigned to that active SOS |
| `GET /mechanics/{id}/location` | the mechanic, or the customer on an active job with them | `{latitude, longitude, asOf}`; `asOf` is the time of the stored position fix (not of this request), in +07:00, and is `null` for a position that has no timestamp; 403 otherwise |
| `PATCH /mechanics/{id}/availability?available=` | the mechanic | |

### Feedback and media
| Method and path | Who | Notes |
|---|---|---|
| `POST /feedback` | the SOS owner, only on a COMPLETED SOS | `{userId, mechanicId, sosId, rating 1.0–5.0, comment}`; the mechanic must be the assigned one; 409 on duplicate |
| `GET /feedback/sos/{sosId}` | participants | |
| `GET /feedback/mechanic/{mechanicId}` | any caller | paging |
| `POST /sos/{sosId}/media` | the owner, a mechanic whose bid is `PENDING` or `ACCEPTED`, or an eligible mechanic while the ticket is still `PENDING` inside its bidding window | multipart field `file`; **JPEG or PNG only** (HEIC is rejected), 10 MB, 8000 px; returns a 15-minute presigned URL |
| `GET /sos/{sosId}/media` | same | 404 when the SOS does not exist **or** the caller may not see it (same as `GET /sos/{sosId}`) |

### Health
`GET /healthy` and `GET /health` answer in SSO's `/health` envelope, so one monitor reads both services. Public through the gateway as `https://api.testing.autofik.com/sos-service/healthy`.

| HTTP | `status` | `code` | `message` | Payload |
|---|---|---|---|---|
| 200 | `success` | `HEALTH_CHECK_SUCCESS` | `ok` | `data` |
| 200 | `success` | `HEALTH_DEGRADED` | `degraded` | `data` — Redis or Kafka is down; SOS falls back and keeps serving |
| 503 | `error` | `HEALTH_DOWN` | `Service unavailable` | `details` — the database is down |

```json
{"status": "success", "message": "ok", "code": "HEALTH_CHECK_SUCCESS",
 "data": {"status": "ok", "database": "connected", "databaseLatencyMs": 3,
          "redis": "connected", "redisLatencyMs": 2, "kafka": "connected", "kafkaLatencyMs": 9,
          "timestamp": "2026-10-18T18:12:37.479Z"}}
```

`data` / `details`: `status` is `ok`, `degraded` or `down`; each of `database`, `redis`, `kafka` is `connected`, `disconnected`, or `unknown` (no client configured), with `<component>LatencyMs` only when connected; `timestamp` is ISO-8601 UTC. No error text: it can name internal hosts. `GET /actuator/health` is Spring's own. All are public.

### Main response shapes
- `SosRequestResponse`: `sosId, problemType, description, locationAddress, status, latitude, longitude, broadcastRadiusKm, createdAt, updatedAt, biddingExpiresAt, jobStartedAt, jobCompletedAt, durationSeconds, rebroadcastCount, user{userId,name,phone,status,refererCode}, vehicle{id,carBrand,carModel,carModelYear,fuelType}, mechanic{…}, pendingCompletionHistoryId`.
- `BidSosResponse`: `bidId, price, status, estimatedDistanceM, estimatedDurationS, estimatedDistanceText, estimatedDurationText, bidAt, respondedAt, mechanic{…}`.
- `MechanicResponse`: `mechanicId, fullName, phoneNumber, email, mechanicRole (UNDER_GARAGE|FREELANCE), referralCode, address, serviceRadiusKm, avgRate, rateCount, availableStatus, latitude, longitude`.
- `SosStatusHistoryResponse`: `id, fromStatus, toStatus, changeAt, proposedAt, approveAt, approvedStatus (PENDING_APPROVAL|ACCEPTED|REJECTED), proposedBy, approvedBy`.
- Enums: `SosStatus` PENDING, ACCEPTED, ON_THE_WAY, ARRIVED, IN_PROGRESS, COMPLETED, CANCELLED, EXPIRED. `BidStatus` PENDING, ACCEPTED, REJECTED, CANCELLED.

## 5. WebSocket (STOMP)

- Endpoint `/ws`. The handshake needs `user-context` or `mechanic-context` (same rules as §1); without it the upgrade is refused with 403. Identity is checked at connect only.
- Heartbeat 10 s / 10 s. App destination prefix `/app`. User queues are `/user/queue/...`.
- The first frame after the socket opens must be `CONNECT` (`accept-version:1.2`); anything sent before it gets `ERROR message:Unknown session` and the socket is closed.
- **Subscribe** to per-SOS topics only for an SOS you may see (owner, bidder, or an eligible mechanic while bidding is open); wildcards are refused. **A refused SUBSCRIBE ends the whole connection** (ERROR frame, then close), private queues included: reconnect, then subscribe only to SOS you are part of.
- A client may SEND only to `/app/**`.

**Send (client → server).** Every command is answered on the caller's own queue. `clientMessageId` is optional (at most 64 characters) and is echoed in the reply or error so the app can match them.

| Destination | Who | Payload | Success reply |
|---|---|---|---|
| `/app/bids` | mechanic | `{sosId, price, clientMessageId?}` (price at least 0.01) | `/user/queue/bid-results`: `{type: "BID_PLACED", clientMessageId, bid: BidSosResponse}`. Same rules as `POST /bids`; the owner also gets `BID_RECEIVED` on `sos-updates` |
| `/app/bids/decision` | customer (SOS owner) | `{bidId, status: ACCEPTED\|REJECTED, clientMessageId?}` | `/user/queue/bid-results`: `{type: "BID_DECIDED", clientMessageId, bid}`. Same effects as `PATCH /bids/{bidId}/status` |
| `/app/bids/cancel` | mechanic (the bid's owner, only while PENDING) | `{bidId, clientMessageId?}` | `/user/queue/bid-results`: `{type: "BID_WITHDRAWN", clientMessageId, bid}` |
| `/app/bids/sync` | any participant | `{sosId, clientMessageId?}` | `/user/queue/bid-results`: `{type: "BIDS_SNAPSHOT", sosId, clientMessageId, bids: BidSosResponse[]}`. The owner gets every bid, a mechanic only their own. Use it after a reconnect |
| `/app/sos/open` | mechanic | `{clientMessageId?}` | each SOS still open for this mechanic is re-sent as `SOS_CREATED` on `/user/queue/sos-new-request`, then `/user/queue/bid-results`: `{type: "OPEN_SOS_SYNCED", clientMessageId, count}`. Use it after a reconnect |
| `/app/mechanic/location` | mechanic | `{latitude, longitude, sosId?}` | **no reply** (a ping has no ack). Broadcast on `/topic/sos/{sosId}/location` only while this mechanic holds the accepted bid on a live SOS. With `sosId` every ping is broadcast; without it the job is looked up at most once per 10 s |

**Errors** for every command above arrive on `/user/queue/errors` as `{error, status, clientMessageId}`; the socket stays open. `status` is the one REST would give for the same failure:

| `status` | Typical cause | `error` |
|---|---|---|
| 400 | bad UUID, missing field, price below 0.01, coordinates outside Cambodia, body not JSON | `"Invalid message"`, or the service's own message for a rule it checks |
| 403 | wrong role (a customer bidding or sending a location, a mechanic deciding a bid), not your bid or SOS | `"You are not allowed to perform this action"` |
| 404 | unknown SOS or bid | e.g. `"SOS request not found: <id>"` |
| 409 | duplicate bid, bidding closed, bid no longer PENDING, deciding a bid already decided | the service's message |
| 429 | rate limit | the service's message |
| 503 | the server is busy (bid queue full, database unavailable or the ticket is locked by another request for over 5 s) | e.g. `"Too many bids in progress, retry shortly"`; retry after a short wait |
| 500 | unexpected | `"Internal server error"` |

`clientMessageId` is null when the frame did not carry one (location pings never do).

| Destination | Receiver | Payload |
|---|---|---|
| `/user/queue/sos-new-request` | eligible mechanics | `SOS_CREATED`: `type, sosId, title, body, photoUrls[≤3], estimate{remainingDistanceM, remainingDurationS, remainingDistanceText, remainingDurationText}` (recipient fields are null) |
| `/user/queue/sos-updates` (customer) | the owner | `BID_RECEIVED {type, sosId, bid}`, `BID_CANCELLED {type, sosId, bidId}`, `COMPLETION_REQUESTED {type, sosId, historyId, approveBy}` (`approveBy` is when it will be approved automatically), `COMPLETION_AUTO_APPROVED {type, sosId}`, `ARRIVAL_REQUESTED {type, sosId, historyId, approveBy}` (show a pop-up: confirm, or "not here"), `ARRIVAL_AUTO_CONFIRMED {type, sosId}`, `CUSTOMER_NO_SHOW {type, sosId, fromStatus}` (the mechanic waited and ended the job; the ticket is now CANCELLED), `BIDDING_EXPIRED {type, sosId, retriesLeft, attemptsLeft}`, `SOS_AUTO_REBROADCAST {type, sosId, newRadiusKm, …}`; and **status frames without a `type`**: `{sosId, mechanicId, userId, fromStatus, toStatus, changedAt}` for ON_THE_WAY, ARRIVED and IN_PROGRESS |
| `/user/queue/sos-updates` (mechanic) | the winner / the losers / cancelled | winner: `BID_ACCEPTED {type, bidId, sosId, mechanicId, userId, latitude, longitude, acceptedAt}` (`latitude`/`longitude` are the customer's position); losers: `BID_REJECTED {type, sosId, bidId}`; `COMPLETION_REJECTED {type, sosId, historyId}`; `ARRIVAL_REJECTED {type, sosId, historyId}` (the customer says the mechanic is not there; the ticket stays ON_THE_WAY and the mechanic may ask again); a status frame after the customer approves completion or confirms arrival; **`SOS_CANCELLED {type, sosId, fromStatus}` when the customer cancels**, sent to the assigned mechanic (`fromStatus` is `ACCEPTED`, `ON_THE_WAY`, `ARRIVED` or `IN_PROGRESS`: stop driving) and to every mechanic with a pending bid (`fromStatus` is `PENDING`) |
| `/topic/sos/{sosId}/location` | subscribers of that SOS | `{sosId, mechanicId, latitude, longitude, timestamp (+07:00), remainingDistanceM, remainingDurationS, remainingDistanceText, remainingDurationText}`; the `remaining*` fields are null when there is no ETA |
| `/topic/sos/{sosId}/media` | subscribers of that SOS | `{sosId, mediaId, uploadedByRole, uploadedById, uploadedAt}` |

Location frames normally arrive through Redis pub/sub and through Kafka when Redis is unavailable. Order by `timestamp` if you must be exact.

**Not sent over WebSocket:** expiry to bidders (the owner gets `BIDDING_EXPIRED`) and a single bid reject. See Known gaps.

## 6. Push notifications (OneSignal)

Pushes target the OneSignal alias `external_id` = the user's/mechanic's UUID, so **both apps must call `OneSignal.login(<uuid>)`**. The push `data` is `{type, sosId}`. Types used: `SOS_CREATED` (not pushed, WebSocket only), `BID_RECEIVED`, `BID_ACCEPTED`, `BID_REJECTED` (one batched push for all losers), `BID_CANCELLED`, `BIDDING_EXPIRED`, `SOS_AUTO_REBROADCAST`, `COMPLETION_REQUESTED`, `COMPLETION_REJECTED`, `STATUS_ON_THE_WAY`, `STATUS_ARRIVED`, `STATUS_IN_PROGRESS`, `STATUS_COMPLETED`, `STATUS_CANCELLED` (to the customer), `SOS_CANCELLED` (to the assigned mechanic, and one batched push to mechanics with a pending bid). Delivery is best-effort: a failed push is logged and published to `sos.dlq`, never retried. A redelivered Kafka record does not send a second push (idempotency key).

## 7. Kafka topics

Partitions default to 3, replication factor 1 unless configured. Key is the `sosId` unless noted. Value is JSON.

| Topic | Key | Value |
|---|---|---|
| `sos.created` | sosId | `{sosId, userId, vehicleId, problemType, description, latitude, longitude, locationAddress, createdAt}` |
| `sos.bid.created` | sosId | `{bidId, sosId, mechanicId, price, estimatedDistanceM, estimatedDurationS, estimatedDistanceText, estimatedDurationText, bidAt}` |
| `sos.bid.accepted` | sosId | `{bidId, sosId, mechanicId, userId, latitude, longitude, acceptedAt}` |
| `sos.bid.rejected` | sosId | `{sosId, bidIds[]}` |
| `sos.bid.cancelled` | sosId | `{bidId, sosId, mechanicId, cancelledAt}` |
| `sos.status.updated` | sosId | `{sosId, mechanicId, userId, fromStatus, toStatus, changedAt}`; published for mechanic status changes, completion approval, cancel and expiry (on cancel `mechanicId` is the assigned mechanic, null when none) |
| `sos.notification` | recipient id (null for fan-out) | `{type, recipientId, recipientRole, sosId, title, body, photoUrls, estimate, recipientIds}` |
| `sos.media.uploaded` | sosId | `{sosId, mediaId, uploadedByRole, uploadedById, uploadedAt}` |
| `mechanic.location.updated` | sosId | the location event; **only used when Redis is down** |
| `sos.dlq` | original key | dead-lettered records (raw bytes for malformed input) and push failures |

**Date format on Kafka:** dates are ISO-8601 strings, the same style as REST and WebSocket: `LocalDateTime` fields as `"2026-10-04T10:00:05"` (no zone, server local time) and the location event's `timestamp` as `"2026-10-03T14:05:06.789+07:00"`. (Before 4 October 2026 they were written as arrays `[2026,10,4,10,0,5]` and epoch decimals; SOS still reads that older format, but nothing writes it any more.)

Events, and the WebSocket frames sent from the same code, are published after the database transaction commits, so a rollback publishes nothing and a consumer never sees an event for work that did not happen. There is no outbox: an event lost to a broker outage, or to a crash between the commit and the send, is not replayed. Several events from one request keep their order.

## 8. Known gaps

What the other teams must know before integrating. Tracked in the vault audit and the repository issues.

1. **Driver and vehicle rows come from the `user-context` profile.** The first request with `phoneNumber`, `profile.username` and `vehicles[]` creates the driver and the vehicles; later requests keep name, phone and each vehicle's brand, model, year, fuel type and plate in step with SSO. SOS never deletes a vehicle, never changes `status` or `referralCode`, and skips a vehicle that already belongs to another driver. **If the phone in the header belongs to another SOS user, that user's phone is replaced by `released:<their id>` and the caller takes it**, so this is only safe while the SOS port is reachable only from the internal gateway (SIT-4). A header with no profile still gets 404 "User not found" for a driver SOS has never seen.
2. **There is no mechanic-side cancel.** A mechanic who cannot attend cannot release the job; the customer must cancel. After a customer cancel the assigned mechanic and pending bidders are notified (`SOS_CANCELLED`), but pending bids stay `PENDING` in the database until withdrawn.
3. **The completion push does not carry the `historyId`.** After a push or a missed `COMPLETION_REQUESTED` frame the app reads `pendingCompletionHistoryId` and `pendingCompletionApproveBy` from `GET /sos/{sosId}`. An unanswered request is approved automatically after the window (default 2 minutes, `SOS_COMPLETION_APPROVAL_WINDOW_SECONDS`); the product owner should confirm that is the wanted behaviour and the length.
4. **Expiry and a single bid reject send no WebSocket frame** to bidders.
5. **A mechanic cannot re-bid after withdrawing**, and the automatic widening rounds re-offer the SOS to mechanics who have not bid yet.
6. **A mechanic who misses the WebSocket frame never sees a new SOS:** there is no REST list of open nearby SOS.
7. **There is no endpoint to create a mechanic or write skills** (`POST /mechanics` and the skill `POST`, `PUT` and `DELETE` were removed). When the `mechanic-context` header carries the SSO profile (`profile`, `phoneNumber`, `mechanicType`, `skillService`, `avgRate`), the first request creates the mechanic and later requests keep name, phone, email, role, service radius, skill tags and rating in step with SSO. A header with no profile does not create a row, so the gateway must send the profile; if its profile call fails it sends identity only, and a brand-new mechanic then has no row (and gets no offers) until a request carries the profile. Availability, location and the rating count stay this service's own.
8. **SOS does not store or check KYC.** A mechanic must be KYC-verified to bid; SSO or the gateway has to refuse unverified mechanics before the request reaches this service.
9. **Mechanic profile fields are limited:** `fullName` and `email` 30 characters, `phoneNumber` 20, with no validation message; longer values fail with 409.
10. **Plan, subscription and tag-verification endpoints do not exist,** and there is no service-to-service authentication.
11. **Run one replica:** the WebSocket broker and the bidding-expiry timers are in memory. A lost or failed timer is caught by a periodic sweep (default every 30 s, `sos.expiry.sweep-interval-ms`), so a ticket can stay `PENDING` up to that long past its window. Expiry takes the same ticket lock as accept and cancel, so whichever commits first wins. The timers and all the sweeps share one scheduler pool (`sos.scheduler.pool-size`, default 4); with 1000 tickets expiring within seconds of each other the last expiry was about 7 s late at p95 and 14 to 19 s at worst (load test, 2026-10-09).
12. **Mechanic and driver details are visible to any authenticated caller** on `GET /mechanics/{id}` and `GET /feedback/mechanic/{id}`, and an eligible mechanic sees the customer's name and phone before bidding.
13. **Timestamp formats differ** between REST, WebSocket, location and Kafka (§2, §7); the container timezone is not pinned.
14. **Photos:** only JPEG and PNG are accepted.

## 9. Configuration the integrator needs

Required environment variables (no defaults): `SPRING_PROFILES_ACTIVE`, `DB_HOST`, `DB_PORT`, `DB_NAME`, `DB_USERNAME`, `DB_PASSWORD`, `DB_POOL_MAX`, `DB_POOL_MIN_IDLE` (set equal to `DB_POOL_MAX`), `REDIS_HOST`, `REDIS_PORT`, `KAFKA_BOOTSTRAP_SERVERS`, `SERVER_PORT`, `GOOGLE_MAPS_API_KEY`, `ONESIGNAL_APP_ID`, `ONESIGNAL_API_KEY`, `S3_ACCESS_KEY`, `S3_SECRET_KEY`, `MEDUSA_BASE_URL`, `MEDUSA_PUBLIC_KEY`. With the `prod` profile also `WEBSOCKET_ALLOWED_ORIGINS`. `S3_ENDPOINT` and `S3_BUCKET_NAME` default to a real host and bucket: set them explicitly per environment.

- **Never use the `dev` profile outside a laptop.** It enables `websocket.dev-insecure-handshake`, which lets any client connect as any user. The service refuses to start with that flag under any other profile.
- The schema is created by Hibernate; there are no migrations yet. `prod` uses `ddl-auto: validate`, so the schema and the PostGIS extension must exist before the first start.
- `SOS_ARRIVAL_APPROVAL_WINDOW_SECONDS` (default 60) is how long a customer has to answer an arrival request before ARRIVED is confirmed for them; `SOS_CUSTOMER_WAIT_MINUTES` (default 10, 0 turns the action off) is how long after ARRIVED a mechanic must wait before `customer-no-show`.
- `SOS_GATEWAY_SECRET` (default blank = off) and `SOS_GATEWAY_HEADER` (default `X-Edge-Auth`): the shared secret the internal gateway sends on every request. Under the `prod` profile a blank secret logs an error at startup.
- `SOS_COMPLETION_APPROVAL_WINDOW_SECONDS` (default 120) is how long a customer has to answer a completion request; `SOS_COMPLETION_SWEEP_INTERVAL_MS` (default 15000) is how often overdue requests are looked for.
- Tracing: `JAEGER_ENABLED` (default `true`; only `false` turns export off), `JAEGER_SERVICE_NAME` (default `autofik-sos-service`), `JAEGER_EXPORTER_OTLP_ENDPOINT` (default `http://localhost:4318/v1/traces`), `JAEGER_SAMPLE_RATIO` (default `1`) — the same variables, with the same meanings, as the internal gateway and SSO. SOS continues the gateway's W3C `traceparent` and adds `traceparent` / `tracestate` / `baggage` headers to every Kafka record it publishes; a consumer that does not trace can ignore them (the JSON value is unchanged).
- Medusa is called on every SOS create (timeouts 2 s connect, 3 s read; `medusa.connect-timeout-ms`, `medusa.read-timeout-ms`).
