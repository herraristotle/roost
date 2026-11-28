# 01 — MMS reuse study (decision gate)

**Phase 1 deliverable.** Deep comparison of how `android-sms-gateway` and `LibreSMS` actually do MMS,
what is reusable under which licence, the gaps neither covers, verification against current Android
platform behaviour, and a recommended strategy.

Everything below was read out of the source trees. Where a project's documentation disagrees with its
code, the code wins and the discrepancy is named.

---

## 0. The headline finding

Three of the four reference projects claim MMS support. Only **one** of them can actually send and
receive MMS on a modern phone, and even that one cannot do it alone:

| | Sends MMS? | Receives MMS unaided? | Can hold the SMS role? |
|---|---|---|---|
| **android-sms-gateway** | ✅ yes, correctly | ❌ **no** — it waits for *another* app to download, then reads the provider | ❌ **no** — manifest lacks every role-qualifying component |
| **LibreSMS** | 🟡 yes, but fragile | ❌ no — receiver never reads the push, never downloads | ❌ no |
| **httpsms** | ✅ yes (same klinker `PduComposer` shape) | ❌ no — drops `m-notification.ind` | ❌ no |
| **SmsHttpServer** | ❌ | ❌ | ❌ |

So the project cannot be assembled by picking one reference and extending it. We must combine the
gateway's send path with a receive path that **none of the four implements**, and we must supply the
manifest components that let the app hold the SMS role in the first place.

That is the central conclusion of this phase, and it is the reason Phase 1 exists.

---

## 1. Send path, compared

### 1.1 android-sms-gateway — delegate to the platform (correct)

`app/src/main/java/me/capcom/smsgateway/modules/mms/MmsSender.kt` (202 lines):

| Step | Code | What it does |
|---|---|---|
| 1 | `buildSendReq()` | Builds an AOSP `SendReq`: `to[]` from `phoneNumbers`, optional `subject`, optional explicit `from`, a `text/plain` part (`charset=UTF_8`, `contentLocation`/`contentId`/`name`), then one `PduPart` per attachment with `contentType`, `contentLocation`, `contentId`, `name`, raw bytes. Sets `messageSize` as a hint. |
| 2 | `AospPduComposer(context, req).make()` | Real AOSP PDU encoder (`modules/mms/pdu/aosp/`, 15 files, Apache-2.0, original AOSP/Esmertec headers preserved). Throws if it returns null. |
| 3 | `writePduFile()` | `filesDir/mms-out/<sha256(messageId)>.pdu` |
| 4 | `FileProvider.getUriForFile()` + `grantUriPermission` to **`com.android.phone`** and **`com.android.mms.service`** | The platform needs read access to the PDU |
| 5 | `getSmsManager(subId).sendMultimediaMessage(ctx, uri, null, null, sentIntent)` | **Delegates the entire transport to the platform** |
| 6 | `EventsReceiver.ACTION_MMS_SENT` with `EXTRA_MESSAGE_ID` / `EXTRA_PDU_PATH` | Sent/failure callback |
| 7 | `MessagesService.mapMmsError()` | `MMS_ERROR_INVALID_APN`, `NO_DATA_NETWORK`, `UNABLE_CONNECT_MMS`, `HTTP_FAILURE`, `IO_ERROR`, `RETRY`, `CONFIGURATION_ERROR`, `UNSPECIFIED` → readable strings |
| 8 | `MmsSender.cleanup()` | Deletes the PDU file after the state fires |

**What the platform does for us here, which we would otherwise have to reimplement:** APN selection
for the active subscription, bringing up the MMS-capable network, applying the MMS proxy, HTTP POST
to the MMSC, `m-send.conf` handling, and per-SIM routing. This is the single biggest correctness win
available in any of the four repos.

**Caveats found in code:**

- `getSmsManager(null)` falls back to the *default* subscription; `selectSimNumber()` in
  `MessagesService` picks a SIM when the caller did not specify one, but the MMS path does not
  auto-select a SIM the way the SMS path does — an MMS with no `simNumber` goes to the default sub.
- No attachment downscaling or size check. `docs/MMS.md` says carriers accept "300 KB to 1.2 MB" and
  suggests downscaling, but nothing in `MmsSender` enforces it. A 4 MB phone photo will be rejected
  by the MMSC with `MMS_ERROR_IO_ERROR` or silently dropped.
- No retry loop of its own; `MMS_ERROR_RETRY` is surfaced to the caller, not retried.
- Group MMS is expressed only as multiple `to[]` entries. There is no `thread_id` and no
  reconstruction of the carrier's group thread on receive.
- Sent state means "MMSC accepted the POST", which is explicitly not delivery. `docs/MMS.md`
  documents this honestly.

### 1.2 LibreSMS — do the transport by hand (fragile)

`LibreSMS/Services/SmsSenderService.cs:163-265` + `:474-732`:

1. `SendMmsAsync` takes the process-wide `SemaphoreSlim(1,1)` shared with SMS.
2. Collects attachments: base64 (data-URI prefix stripped) or downloads image URLs with a dedicated
   `HttpClient` (30 s).
3. `MmsBuildPdu()` hand-writes WAP-209 bytes: `X-Mms-Message-Type 0x8C 0x80` (m-send.req),
   `Transaction-ID 0x98`, `MMS-Version 0x8D 0x92` (1.2), `Date 0x85`, `From` insert-address-token
   `0x89 0x01 0x81`, **a single `To 0x97`** as `digits/TYPE=PLMN`, `Message-Class Personal`,
   `Expiry` 7 days, **`X-Mms-Delivery-Report: No 0x86 0x81`**, `Content-Type 0x84`.
4. Body: a SMIL part (`application/smil`, cid `smil`), optional `text/plain`, one part per
   attachment, outer `multipart/related` with `P_DEP_START <smil>` and `P_CT_MR_TYPE`.
5. `AcquireMmsNetworkAsync`: `NetworkRequest` with `TransportType.Cellular` + `NetCapability.Mms`,
   30 s callback, 40 s CTS.
6. `GetMmsApnSettings`: queries `content://telephony/carriers/preferapn` for `mmsc,mmsproxy,mmsport`,
   **falls back to hardcoded AT&T**.
7. `PostPduToMmscAsync`: `HttpClient` POST of the raw PDU, `Content-Type: application/vnd.wap.mms-message`,
   60 s timeout, success = 2xx. Response body logged only.

**Defects that make this unsuitable as a model:**

- **The network binding does not work.** `MmsNetworkHandler.SendAsync` creates a throwaway
  `Java.Net.Socket`, closes it, then calls `ConnectivityManager.SetProcessDefaultNetwork(_net)` —
  deprecated since API 23 and inert on current Android. The real `HttpClient` socket is never bound
  (`Network.bindSocket()` is never called, `bindProcessToNetwork()` is never called). On Wi-Fi the
  POST can leave over Wi-Fi and never reach the MMSC. This is the bug that makes hand-rolled MMS
  transports unreliable, and it is subtle enough that it looks like a carrier problem.
- **Hardcoded AT&T MMSC** on APN-query failure, combined with a `network_security_config.xml` that
  permits cleartext **only** for `mmsc.mobile.att.net` / `proxy.mobile.att.net` — so on any other
  carrier the fallback path is blocked by the platform, and on AT&T the fallback hides real APN bugs.
- **One recipient only** (`SendMmsRequest.To` is a `string`) → no group MMS.
- **No delivery report** (`0x86 0x81` = No), no `m-send.conf` parsing, no `X-Mms-Message-Id` capture.
- No downscaling, no size guard, no retry.
- No per-SIM: `SmsManager.Default` throughout.

### 1.3 httpsms — same shape as the gateway

`FirebaseMessagingService.handleMmsMessage()` downloads attachment URLs, builds
`com.google.android.mms.pdu_alt.SendReq` + `PduBody` + `PduComposer` (from
`com.klinkerapps:android-smsmms:5.2.6`), writes `pdu_<id>.dat`, `FileProvider`, then
`sendMultimediaMessage`. Hard cap 1.5 MB total. Single recipient (`sendReq.to = arrayOf(contact)`).
Useful only as independent confirmation that the gateway's approach is the standard one — and note
it is AGPL, so nothing may be copied.

### 1.4 Verdict on send

**Use the gateway's path.** It is the only one that lets the platform own APN/network/proxy handling,
it is Apache-2.0, and it already handles multi-recipient `to[]` and per-subscription managers. Add
what it lacks: attachment downscaling + size guard, `MMS_ERROR_RETRY` retry with backoff, and SIM
auto-selection parity with the SMS path.

---

## 2. Receive path, compared

This is where all four projects fail, in different ways. The receive path has **four** distinct
stages, and each project implements a different subset:

| Stage | gateway | LibreSMS | httpsms |
|---|---|---|---|
| **A.** Receive `WAP_PUSH_DELIVER` and parse `m-notification.ind` | ✅ `MmsReceiver` + `MMSParser` (AOSP `PduParser`, handles unknown headers gracefully) | ❌ receiver ignores the PDU entirely | 🟡 parses, but only handles `RetrieveConf` |
| **B.** Ask the platform to download (`downloadMultimediaMessage`) | ❌ **never called** | ❌ never called | ❌ never called |
| **C.** Read the downloaded message from `content://mms` (parts, addr, `sub_id`) | ✅ `MmsContentObserver` + `MmsContentReader` | 🟡 picks the newest row blindly | ❌ |
| **D.** Store attachments, dedupe, emit event | ✅ `MmsAttachmentStorage` (`mms-in/<sha256>/<partId>`), `buildId` + Room `REPLACE`, `mms:downloaded` webhook | 🟡 base64 into a GET URL | ❌ |

### 2.1 gateway, in detail

`MmsReceiver` (160 lines) is correct up to stage A:

- Registered **dynamically** for `WAP_PUSH_RECEIVED_ACTION` with MIME `application/vnd.wap.mms-message`
  (`registerReceiver(..., RECEIVER_EXPORTED)` on T+), and statically in the manifest with
  `android:permission="android.permission.BROADCAST_WAP_PUSH"`, priority 999, `android:enabled="false"`
  (enabled at runtime by `ReceiverService.start()`).
- Extracts `bundle.getByteArray("data") ?: getByteArray("pdu")`, logs a SHA-256 of it, parses with
  `MMSParser.parseMNotificationInd()` → `NotificationInd` → message id, transaction id, date, from,
  subject, size, content class, content location, and a list of ignored headers.
- Emits an `InboxMessage.MmsHeaders` → `mms:received` webhook (metadata only).
- `SubscriptionsHelper.extractSubscriptionId(context, intent)` reads `EXTRA_SUBSCRIPTION_INDEX` /
  `EXTRA_SLOT_INDEX` so the message is attributed to the right SIM.

`MmsContentObserver` (265 lines) covers stage C well:

- Initialises a high-water mark to `MAX(_id)` on first run (so it does not re-import history).
- Observes `content://mms` and queries `_id > mark AND m_type = 132 AND msg_box = 1` ordered by `_id`
  — i.e. **only fully-downloaded inbound MMS**, with no double-processing.
- Retries up to 3× at 1.5 s because the `addr`/`part` sub-tables can lag the parent row insert.
- Advances the mark in `finally` so one broken row cannot wedge the queue.
- Guards on `READ_SMS`.

`MmsContentReader` (318 lines) covers stage C's parsing: `sub` (with encoding recovery), `date`
(seconds → ms), `sub_id`, sender from `addr` where `type = 137`, and parts projecting
`_id, ct, text, name, fn, cl, _data` — reading `text/plain` from `_data` when present (1 MiB body
cap), skipping SMIL, and inlining non-SMIL parts up to `mmsMaxInlineAttachmentBytes` (default 1 MiB)
with the rest marked `omitted` and fetchable by part id.

**The hole:** there is no `downloadMultimediaMessage` anywhere in the repository. Combined with the
fact that the app **cannot hold the SMS role** (see §2.4), stage B never happens. `docs/MMS.md`
describes it as if it does ("it calls `SmsManager.downloadMultimediaMessage()`"), and then correctly
describes the fallback ("If the app is *not* the default SMS app, step 2 is handled by whichever app
is default"). In practice the fallback is the only path that exists — which means the gateway can
receive MMS **only while Google Messages (or another default app) is also installed and downloading**.

### 2.2 LibreSMS receive — not a receive path

`Platforms/Android/MmsReceiver.cs` registers `WAP_PUSH_DELIVER` with `BROADCAST_WAP_PUSH`, priority
999 — correct registration — and then:

- never reads `intent.GetByteArrayExtra("data")`, never parses a PDU;
- queries `content://mms` sorted `date DESC` and takes **the newest row in the entire table**;
- reads `type == 137` for the sender and concatenates `text/plain` parts; images/video read via
  `content://mms/part/{id}`; **audio ignored**;
- emits a webhook with a single `from`/`to`.

If it were the default app, nothing would ever be downloaded, because it never issues the retrieve
request. If it is not the default app, `WAP_PUSH_DELIVER` never arrives. Either way the "receive"
is a placeholder that can forward the *previous* MMS as if it were the new one.

### 2.3 httpsms receive

Handles `WAP_PUSH_RECEIVED` (observer action, not `DELIVER`), parses the PDU, and extracts a body
only when it is a `RetrieveConf`. For a normal `NotificationInd` it logs *"body extraction not
implemented"* and drops the message. No MMSC fetch. Effectively SMS-only in practice.

### 2.4 Why nobody can hold the role — the manifest test

A manifest must declare **all** of the following to be eligible for `android.app.role.SMS`. This is
the set given in the Android Developers Blog "Getting Your SMS Apps Ready for KitKat" (2013), which
remains the authoritative description:

1. a receiver for `SMS_DELIVER` requiring `BROADCAST_SMS`;
2. a receiver for `WAP_PUSH_DELIVER` with MIME `application/vnd.wap.mms-message` requiring
   `BROADCAST_WAP_PUSH`;
3. an activity for `ACTION_SENDTO` with `sms:`, `smsto:`, `mms:`, `mmsto:` data;
4. a `Service` for `ACTION_RESPOND_VIA_MESSAGE` requiring `SEND_RESPOND_VIA_MESSAGE`.

There is **no `always-finish` requirement**. An earlier draft of this document claimed one; that was
wrong — there is no such manifest attribute, and AAPT rejects it outright.

Verified by grep:

| Requirement | gateway | LibreSMS |
|---|---|---|
| `SMS_DELIVER` receiver | ❌ absent | ✅ `SmsReceiver` |
| `WAP_PUSH_DELIVER` receiver | ❌ absent (it uses `WAP_PUSH_RECEIVED`) | ✅ `MmsReceiver` |
| `SENDTO` activity | ❌ absent | ✅ `MainActivity` |
| `RESPOND_VIA_MESSAGE` service | ❌ absent | 🟡 declared, but `OnStartCommand` is an empty stub |

LibreSMS is *close* (all four declared, with a stub service) — which explains why its README tells
users to set it as the default app, and why it then misbehaves once it has the role. The gateway
cannot be granted the role at all.

**This is the single most important manifest finding of Phase 0/1.** Our app must declare all four
from day one, or MMS receive is impossible by construction.

---

## 3. Verification against current Android platform behaviour

### 3.1 Default SMS app: what it costs the user

| Fact | Consequence |
|---|---|
| Only the default SMS app receives `SMS_DELIVER` and `WAP_PUSH_DELIVER`; only it may write to the SMS/MMS providers | Roost **must** be the default SMS app to receive MMS and to keep a coherent inbox. There is no second-best option. |
| **RCS is not available to third-party apps.** As of November 2026 there is still no public Android RCS API; Google Messages is the only app that can send RCS ([issuetracker 408010447](https://issuetracker.google.com/issues/408010447), still open; [MakeUseOf, Nov 2026](https://www.makeuseof.com/google-messages-is-the-only-android-app-allowed-to-send-rcs-and-that-should-worry-you)). | While Roost holds the role, the user gets **SMS/MMS only**. Contacts who normally talk to them over RCS will fall back to SMS/MMS — or, if their client is RCS-only for that conversation, the messages may not arrive in the expected format. This is a real, user-visible regression and must be stated up front. It is also why the phone should be **dedicated** to Roost rather than the user's daily driver. |
| Play Store policy: SMS/Call-Log permissions require being the default handler and passing Play review | We are **sideloading**, so Play policy does not apply. Do not plan for Play distribution. |
| The role can be taken away by the user at any time | The app must handle `ACTION_DEFAULT_SMS_PACKAGE_CHANGED` (with `EXTRA_IS_DEFAULT_SMS_APP`) and degrade loudly: keep serving history, refuse to claim it can receive, show a persistent warning. |

### 3.2 Background execution: the gateway's and LibreSMS's strategy is now broken

Both references keep their server alive in a `dataSync` foreground service. On **Android 15+**:

- `dataSync` FGS is capped at **6 hours per 24** (`Service.onTimeout()`), and
- **`BOOT_COMPLETED` receivers may not launch `dataSync`** (nor `camera`, `mediaPlayback`,
  `phoneCall`, `mediaProjection`, `microphone`) — the system throws
  `ForegroundServiceStartNotAllowedException`.

So on Android 16 a `dataSync` server targeting 35+ that is supposed to run 24/7 will (a) die after
six hours and (b) fail to restart after a reboot. Neither reference project has been updated for
this: both target 33 today, so both would inherit the restriction the moment they bump targetSdk.

**Our approach:** stay at **`targetSdk 33`** and use `foregroundServiceType="dataSync"`. Both
Android 15 restrictions are gated on the app's target SDK, not the device's OS, so an app targeting 33
is subject to neither the 6-hour cap nor the boot-launch restriction — on any device, including
Android 16. The S20 is on Android 13, so this is doubly safe. ADR-0006 records the `specialUse`
migration for whenever we raise targetSdk.

Remaining background requirements, all of which we must implement and none of which the references
get fully right:

- `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` (declared by the gateway, never requested at runtime) plus a
  settings deep-link; the user must actually grant it or Doze will suspend the socket.
- `START_STICKY` + `onTaskRemoved` handling; a `PARTIAL_WAKE_LOCK` **with a timeout and a
  re-acquire strategy** (LibreSMS holds one forever with no timeout — a battery bug).
- Boot receiver for `BOOT_COMPLETED`, `MY_PACKAGE_REPLACED`, `QUICKBOOT_POWERON` (the gateway's list
  is good; reuse it).
- A low-importance ongoing notification, with `POST_NOTIFICATIONS` actually declared (LibreSMS omits
  it, so on Android 13+ its notification cannot be shown).
- Because the MMS download is triggered by a broadcast that may arrive while the process is dead, the
  receiver must do its work in a `goAsync()`/short-work pattern and hand the long part to a
  `WorkManager` job with a foreground notification.

### 3.3 MMS download authorisation — verified, with one open question

**Verified (AOSP source).** The MMS push is delivered *only* to the default SMS app.
`frameworks/opt/telephony/src/java/com/android/internal/telephony/WapPushOverSms.java:396-419`:

```java
Intent intent = new Intent(Intents.WAP_PUSH_DELIVER_ACTION);
...
// Direct the intent to only the default MMS app. If we can't find a default MMS app
// then sent it to all broadcast receivers.
ComponentName componentName = SmsApplication.getDefaultMmsApplicationAsUser(mContext, true, userHandle);
if (componentName != null) {
    intent.setComponent(componentName);   // deliver to this receiver only
```

This matches the platform documentation ("only the default SMS app receives the new
`WAP_PUSH_DELIVER_ACTION` intent when a new MMS arrives", Android Developers Blog, KitKat, 2013) and
the current API reference for `Telephony.Sms.Intents`. Consequence: a non-default app never receives
the `content-location` URL, so it cannot download the message by any route. This alone proves MMS
receive requires the role.

**Not verified (do not rely on it).** Whether `SmsManager.downloadMultimediaMessage()` *itself*
additionally checks the role. `SmsManager` resolves a subscription and calls the system `MmsManager`
service; the AOSP `MmsService.downloadMessage()` calls `enforceSystemUid()` (system-only entry), so the
authorisation is decided in the framework layer above it. I could not locate the `MmsManager` source
in the public tree to confirm a role check, so treat this as unknown. It does not change the design —
we will hold the role anyway — but Phase 3 must not assume a specific failure mode. Test on hardware:
hold the role, receive an MMS, confirm `content://mms` gains a row with `m_type=132`; then release the
role and observe what the download call actually returns.

## 4. What is directly reusable, and under what licence

| Artefact | Licence | Reuse |
|---|---|---|
| `modules/mms/pdu/aosp/*` (15 files: `PduComposer`, `PduParser`, `SendReq`, `NotificationInd`, `RetrieveConf`, `PduPart`, `PduBody`, `EncodedStringValue`, `CharacterSets`, …) | Apache-2.0 (AOSP/Esmertec headers intact) | **Copy verbatim.** Keep the copyright headers. This is the highest-value, lowest-risk reuse available. |
| `MmsSender.kt` (send orchestration) | Apache-2.0 | **Port**, with additions: downscale, size guard, retry, SIM parity. |
| `MmsReceiver` + `MMSParser` (push parse) | Apache-2.0 | **Port**, then add the missing stage B. |
| `MmsContentObserver` + `MmsContentReader` + `MmsAttachmentStorage` | Apache-2.0 | **Port.** These are good; the `_id` watermark and the sub-table retry are worth keeping exactly. |
| `SubscriptionsHelper` | Apache-2.0 | **Port.** Clean multi-SIM abstraction incl. `getPhoneNumber()` fallbacks on 13+. |
| `AuthScopes`, `JwtService`, webhook queue + `PayloadSingingPlugin` | Apache-2.0 | **Port the design**; replace JWT internals with our own key handling. |
| LibreSMS `MmsBuildPdu` | **No licence** | **Read for understanding only.** Do not copy. Use the AOSP composer instead, which is both licensed and correct. |
| LibreSMS APN/network code | **No licence** | **Do not copy, do not imitate.** It is broken (§1.2). |
| httpsms everything | **AGPL-3.0** | **Ideas only.** Reimplement: atomic claim, scheduled pacing, expiry/retry, webhook JWT, emulator harness. |

---

## 5. Gaps neither project covers, and how we close them

| Gap | Why it matters | How we close it |
|---|---|---|
| **Stage B: actually downloading inbound MMS** | Without it, a default SMS app silently swallows MMS | `WAP_PUSH_DELIVER` → parse `m-notification.ind` → persist a `pending_download` row → `SmsManager.downloadMultimediaMessage(...)` with a `PendingIntent` → on success read the retrieve-conf from `content://mms` and complete the row. Retry with backoff on `MMS_ERROR_RETRY` / `NO_DATA_NETWORK`. |
| **Group MMS threads** | Group texts are the main use of MMS in 2026 | Outbound: multiple `to[]` (gateway already does this) + a local `conversation` keyed by the normalised participant set. Inbound: read **all** `addr` rows (`type` 137 FROM, 151 TO, 130 BCC), not just the sender, and match to an existing conversation by participant-set hash; create one if none. Persist the provider `thread_id` as a secondary hint. |
| **Large media** | A 4 MB photo is rejected by the MMSC or silently dropped | Downscale/re-encode before composing: JPEG/WebP to a configurable max edge (e.g. 1600 px) and target size (e.g. 900 KB), quality search; refuse over a hard cap with a clear error. For *received* parts, never inline >1 MiB (gateway's rule) — stream from disk on demand. |
| **Carrier quirks** | Verizon drops self-send; some MMSCs back off 5–60 min after a malformed PDU | Detect self-send and warn. Treat `MMS_ERROR_RETRY` as backoff, not failure. Surface `MMS_ERROR_INVALID_APN` with a "check your APN" hint. Keep an on-device PDU dump (opt-in) for debugging. |
| **Multi-SIM MMS** | **Out of scope for v1** — the user has a single eSIM. | Not built. `sub_id` is still read on receive and stored, so a future dual-SIM device needs no schema change. |
| **Real-time to clients** | None of the four has it; webhooks are server-to-server | SSE stream from the on-device server (ADR-0004), resumable via `Last-Event-ID`. |
| **Attachment size limits on receive** | Inlining a 10 MB video into JSON is a memory bomb | Metadata always; bytes only via a dedicated authenticated endpoint with `Range` support. |
| **Idempotency across retries** | Both the client and the phone retry | Client-supplied `Idempotency-Key`; unique index on `(conversation, key)`; the phone returns the original result on replay. |

---

## 6. Recommended MMS strategy

**Send:** AOSP `PduComposer` → `FileProvider` → `SmsManager.createForSubscriptionId(subId)
.sendMultimediaMessage(...)`, with pre-send downscaling, a hard size cap, `MMS_ERROR_*` mapping, and
bounded retry/backoff. Take the gateway's implementation nearly as-is (Apache-2.0), fix the three
gaps above.

**Receive:** implement the full four-stage path ourselves, because no reference does:

```
WAP_PUSH_DELIVER (default SMS app only)
  → MmsReceiver: parse m-notification.ind (AOSP PduParser)          [port from gateway]
  → persist inbound_mms(status=pending_download, message_id, txn_id, sub_id)
  → SmsManager.downloadMultimediaMessage(ctx, contentLocation, null, null, pi)
  → PendingIntent → WorkManager job
  → read content://mms/<id> (m_type=132): sub, date, sub_id, addr[], part[]
  → group-thread resolution from addr[]                              [new]
  → store parts to filesDir/mms/<sha256>/<partId>, metadata in DB    [port from gateway]
  → status=complete, emit SSE event + optional webhook
```

**Role:** declare all four role-qualifying components from the first commit (`SMS_DELIVER`,
`WAP_PUSH_DELIVER`, `SENDTO`, `RESPOND_VIA_MESSAGE`, plus `BROADCAST_SMS` /
`BROADCAST_WAP_PUSH` permissions). Request the role **before** requesting `READ_SMS`/`RECEIVE_SMS`
(the platform requires that ordering). Handle role loss.

**Background:** `dataSync` FGS at targetSdk 33 (no 6-hour cap, boot-startable) + boot receiver +
battery-optimisation exemption + `START_STICKY` + a timed wake lock. On the S20 the binding
constraint is Samsung's battery manager, not AOSP.

**Fallback if the user will not give up the role on their main phone:** the project becomes
SMS-only + MMS-send-only, with MMS receive delegated to whichever app is default. That is a
material scope reduction and should be an explicit decision, not a silent degradation.

---

## 7. Decision needed

This phase stops here because the remaining choices are about **your hardware and your phone
habits**, not about code:

All three were answered on 2026-11-28 and are now fixed inputs:

1. **Dedicated spare phone** — accepted. Roost becomes the default SMS app; no RCS on that device.
2. **Samsung Galaxy S20, Android 13 (API 33), single eSIM.** Consequences: `targetSdk 33` (no Android
   15 FGS restrictions — ADR-0006), API 33 emulator image for tests, and Samsung's battery manager is
   the primary operational risk, not AOSP.
3. **Carrier: to be recorded on first hardware test.** APN/MMSC limits, group-MMS aliasing and
   self-send behaviour are carrier-specific and cannot be designed around blind; Phase 3 captures them
   from the device's own APN table and a single controlled real-MMS test.

The remaining open item is the hardware verification in §3.3 (whether `downloadMultimediaMessage`
refuses a non-default caller), which does not block design.

Everything else — VPN choice, stack, API shape, threat model — I can decide with justification in
Phase 2 and record as ADRs.
