# Main Platform ↔ Android Driver App Sync & Integration Specification

**Target Repository:** Main AnyTrader / AnyRoller Web & Backend Platform (`server.ts`, `src/server/*`, `src/components/passenger/PassengerBooking.tsx`, `src/components/driver/RideChat.tsx`, `firestore.rules`)  
**Companion Client:** Standalone Native Android **AnyRoller Driver** App (`applicationId: com.anyroller.driver`)  
**Shared Firebase Project:** `anytradercombined`  
**Shared Named Firestore Database ID:** `ai-studio-anytrader-44dab8b3-bbc9-4352-b725-2cbe7a1dfd2a` *(NEVER `(default)`)*

---

## Executive Summary

The standalone Android **AnyRoller Driver** app is already aligned with all 32 existing Express REST endpoints, the named Firestore database, `firestore.rules`, and FCM push channels (`ride_offers_urgent` and `ride_chat_updates`).

However, a full line-by-line audit of the main AnyTrader/AnyRoller backend and `PassengerBooking.tsx` revealed **6 critical/high-impact bugs on the main platform** (plus **4 recommended enhancements**) that will cause broken offer acceptance, blank driver details on the passenger screen, silent 401 push failures, missing passenger live GPS dots, or stuck passenger screens during abandonment if not updated on the main platform before live deployment.

### Quick Priority Checklist
- [ ] **P0-1 (`src/server/driverAuthorization.ts`)**: Allow `POST /api/rides/accept` to accept a driver's own `"offered"` ride instead of returning `409 Conflict`.
- [ ] **P0-2 (`src/server/driverAuthorization.ts`)**: Stamp verified driver profile fields (`driverName`, `driverPhone`, `vehicleInfo`, `vehiclePlate`, `driverRating`, `driverRequirePasscode`, `acceptedAt`) onto `ride_requests/{rideId}` on accept.
- [ ] **P0-3 (`src/server/driverAuthorization.ts` + `firestore.rules` + `PassengerBooking.tsx`)**: Stamp `driverId` onto `live_tracking/{passengerId}` on accept (and clear on trip end) so the assigned driver passes `firestore.rules` and sees the passenger's live blue GPS dot.
- [ ] **P0-4 (`src/components/passenger/PassengerBooking.tsx` + `RideChat.tsx`)**: Fix `assignedDriverInfo?.driverId` → `assignedDriverInfo?.uid` AND attach `Authorization: Bearer <idToken>` headers to all `/api/chat-push` fetch calls (currently failing silently with `401 Unauthorized`).
- [ ] **P0-5 (`src/components/passenger/PassengerBooking.tsx`)**: Add a handler for `status === "rider_abandoned"` so the passenger UI does not freeze after driver 2-step abandonment.
- [ ] **P0-6 (`server.ts` background dispatch worker + `driverAuthorization.ts`)**: Send `ride_offers_urgent` FCM pushes when the fairness dispatch loop assigns an offer, use `.set(..., { merge: true })` on `driver_status`, and preserve the active ride's `passengerId` in `live_tracking/{driverId}` when accepting a stacked/queued 2nd ride.
- [ ] **P1 Enhancements**: Server-side `POST /api/rides/decline`, server-side FCM pushes inside `transition` & `complete`, `update_eta` (`liveEtaSeconds` / `stackedDriverDelay`) transition action, `POST /api/rides/rate-passenger`, two-way spoken ride chat read-aloud (`P1-6`), and atomic `totalBusinessMileage` increment on ride completion (`P1-7`).

---

## Priority 0 (P0) — Critical Main-Platform Fixes

### P0-1 & P0-2 & P0-3: Fix `executeAcceptRideCommand` (`src/server/driverAuthorization.ts`)

**Current Bugs (Verified at `src/server/driverAuthorization.ts:149-201`):**
1. **409 Conflict on `"offered"` rides (Line 153):**
   Both the server fairness dispatch worker (`server.ts:1285`) and `PassengerBooking.tsx:2443` set `status: "offered"` AND `assignedDriverId: bestDriver`. However, `driverAuthorization.ts:153` checks:
   ```ts
   if (rideData.driverId || rideData.assignedDriverId) {
     throw new ConflictError("Ride has already been accepted by another driver");
   }
   ```
   This rejects the **exact driver the ride was offered to** with HTTP `409`! (The Android app has a rule-compliant Firestore transaction fallback, which bypasses the 409, **but** direct client writes are blocked by `firestore.rules:479` from writing `driverName`, `vehicleInfo`, `vehiclePlate`, `driverPhone`, `driverRating`, `acceptedAt`!)
2. **Missing Driver Identity Fields on `ride_requests/{rideId}` (Lines 167-173):**
   `PassengerBooking.tsx:2513-2524` reads `data.driverName`, `data.vehicleInfo`, `data.vehiclePlate`, `data.driverPhone`, `data.driverRating`, `data.driverRequirePasscode`, and `data.acceptedAt` directly from `ride_requests/{rideId}`. Currently `driverAuthorization.ts:167` only writes `{ driverId, assignedDriverId, status: "accepted", assignedAt, updatedAt }`, causing the Passenger Terminal to show `"Driver"`, `"Taxi"`, `"UNKNOWN"`, no phone number, and ignoring the driver's `requirePasscode` setting.
3. **Stacked Ride Overwrites Active Passenger's Live Tracking Access (Lines 187-200):**
   If a driver already has an `in_progress` ride and accepts a stacked (2nd) ride, unconditionally overwriting `live_tracking/{driverId}` with the 2nd ride's `passengerId` immediately causes `permission-denied` for the **1st passenger's** live map tracker!
4. **Driver Blocked From Reading Passenger Live GPS (`live_tracking/{passengerId}`):**
   `PassengerBooking.tsx:2739` writes passenger GPS to `live_tracking/{user.uid}` with `{ passengerId: user.uid, lat, lng, isPassenger: true }`, without `driverId`. Because `firestore.rules:504-510` requires `driverId == auth.uid` for the driver to read `live_tracking/{passengerId}`, the driver's map cannot display the passenger's live blue GPS dot until `driverId` is stamped onto `live_tracking/{passengerId}`.

**Required Implementation (`src/server/driverAuthorization.ts`):**

Inside `db.runTransaction` in `executeAcceptRideCommand`:

```ts
// 1. Read userRef, rideRef, AND existing driver live_tracking BEFORE any transaction writes
const userRef = db.collection("users").doc(callerUid);
const rideRef = db.collection("ride_requests").doc(rideId);
const driverRef = db.collection("driver_status").doc(effectiveDriverId);
const liveTrackingRef = db.collection("live_tracking").doc(effectiveDriverId);

const [userDoc, rideDoc, existingTrackingDoc] = await Promise.all([
  transaction.get(userRef),
  transaction.get(rideRef),
  transaction.get(liveTrackingRef),
]);

const userData = userDoc.exists ? userDoc.data() || {} : null;
assertAuthoritativeDriverEligibility(userData, callerUid);

if (!rideDoc.exists) {
  throw new BadRequestError("Ride request not found");
}
const rideData = rideDoc.data() || {};

if (
  rideData.status !== "pending" &&
  rideData.status !== "searching" &&
  rideData.status !== "offered"
) {
  throw new ConflictError("Ride is no longer available");
}

// FIX P0-1: Allow the offered driver to accept their own "offered" ride.
// Reject only if already accepted (driverId set) or currently offered to a DIFFERENT driver.
const existingDriverId =
  typeof rideData.driverId === "string" ? rideData.driverId.trim() : "";
const existingAssignedDriverId =
  typeof rideData.assignedDriverId === "string" ? rideData.assignedDriverId.trim() : "";

if (existingDriverId) {
  throw new ConflictError("Ride has already been accepted by another driver");
}
if (existingAssignedDriverId && existingAssignedDriverId !== effectiveDriverId) {
  // Check if offer expired before rejecting (optional grace for expired offers)
  const rawExpiry = rideData.offerExpiresAt;
  const expiryMs =
    typeof rawExpiry === "number"
      ? rawExpiry
      : typeof rawExpiry === "string"
        ? Date.parse(rawExpiry)
        : rawExpiry?.toMillis?.() ?? 0;
  if (!expiryMs || expiryMs > Date.now()) {
    throw new ConflictError("Ride is currently offered to another driver");
  }
}

const passengerId = rideData.passengerId || rideData.userId || rideData.riderId;
if (passengerId === callerUid) {
  throw new BadRequestError("Passengers cannot accept their own ride requests as a driver.");
}
resolvedPassengerId = passengerId || undefined;

// FIX P0-2: Build authoritative driver metadata from users/{callerUid}
const driverName =
  userData?.displayName ||
  userData?.name ||
  [userData?.firstName, userData?.lastName].filter(Boolean).join(" ").trim() ||
  "AnyRoller Driver";

const vehicleInfo =
  userData?.vehicleInfo ||
  [userData?.vehicleColor, userData?.vehicleMake, userData?.vehicleModel]
    .filter(Boolean)
    .join(" ")
    .trim() ||
  userData?.carModel ||
  "Taxi";

const vehiclePlate =
  userData?.vehiclePlate ||
  userData?.licensePlate ||
  userData?.registrationPlate ||
  userData?.plateNumber ||
  "";

const driverPhone = userData?.phone || userData?.phoneNumber || "";
const driverRating =
  typeof userData?.driverRating === "number"
    ? userData.driverRating
    : typeof userData?.rating === "number"
      ? userData.rating
      : 4.9;
const driverRequirePasscode = userData?.requirePasscode === true;
const driverPhotoUrl = userData?.photoURL || userData?.avatarUrl || null;

// Atomic update on ride_requests/{rideId}
transaction.update(rideRef, {
  driverId: effectiveDriverId,
  assignedDriverId: effectiveDriverId,
  status: "accepted",
  driverName,
  driverPhone,
  vehicleInfo,
  vehiclePlate,
  driverRating,
  driverRequirePasscode,
  ...(driverPhotoUrl ? { driverPhotoUrl } : {}),
  acceptedAt: admin.firestore.FieldValue.serverTimestamp(),
  assignedAt: admin.firestore.FieldValue.serverTimestamp(),
  updatedAt: admin.firestore.FieldValue.serverTimestamp(),
});

// FIX P0-6 (Stacked ride safety): Do not overwrite activeRideId / passengerId if already on another active ride
const existingTracking = existingTrackingDoc.exists ? existingTrackingDoc.data() || {} : {};
const isStackedAccept =
  existingTracking.status === "on_ride" &&
  typeof existingTracking.activeRideId === "string" &&
  existingTracking.activeRideId.length > 0 &&
  existingTracking.activeRideId !== rideId;

transaction.set(
  driverRef,
  {
    status: "busy",
    isBusy: true,
    pendingRideId: admin.firestore.FieldValue.delete(),
    ...(isStackedAccept ? { queuedRideId: rideId } : { currentRideId: rideId }),
    lastActiveAt: admin.firestore.FieldValue.serverTimestamp(),
  },
  { merge: true }
);

if (isStackedAccept) {
  transaction.set(
    liveTrackingRef,
    {
      driverId: effectiveDriverId,
      queuedRideId: rideId,
      queuedPassengerId: passengerId || null,
      isStackingEnabled: false,
      updatedAt: admin.firestore.FieldValue.serverTimestamp(),
    },
    { merge: true }
  );
} else {
  transaction.set(
    liveTrackingRef,
    {
      driverId: effectiveDriverId,
      activeRideId: rideId,
      passengerId: passengerId || null,
      riderId: passengerId || null,
      status: "on_ride",
      dropoffLat: rideData.dropoffLat ?? null,
      dropoffLng: rideData.dropoffLng ?? null,
      updatedAt: admin.firestore.FieldValue.serverTimestamp(),
    },
    { merge: true }
  );
}

// FIX P0-3: Stamp assigned driverId onto live_tracking/{passengerId} so the driver can read
// the passenger's live blue GPS dot without hitting firestore.rules permission-denied.
if (passengerId && !isStackedAccept) {
  const passengerTrackingRef = db.collection("live_tracking").doc(passengerId);
  transaction.set(
    passengerTrackingRef,
    {
      passengerId,
      driverId: effectiveDriverId,
      activeRideId: rideId,
      isPassenger: true,
      updatedAt: admin.firestore.FieldValue.serverTimestamp(),
    },
    { merge: true }
  );
}
```

> **Also clean up `live_tracking/{passengerId}` on ride end:** Inside `executeCompleteRideCommand` and `executeCancelRideCommand` (`src/server/rideLifecycleCommands.ts`), when a ride finishes (`completed`, `cancelled`, `rider_abandoned`), clear `driverId` and `activeRideId` on `live_tracking/{passengerId}` via `FieldValue.delete()` so the former driver immediately loses read access to the passenger's live GPS once the trip ends.

---

### P0-4: Fix Passenger & Web Chat Push Calls (`PassengerBooking.tsx`, `RideChat.tsx`, `DriverTerminal.tsx`, `DispatchEngine.tsx`)

**Current Bugs (Verified):**
1. **`PassengerBooking.tsx:624-635` (Incoming Popup Quick Reply)** and **`PassengerBooking.tsx:2232-2243` (1-Tap Quick Messages)**:
   - Checks `if (assignedDriverInfo?.driverId)` and sends `recipientId: assignedDriverInfo.driverId`.
   - **Bug:** `assignedDriverInfo` stores the driver UID under `.uid` (`PassengerBooking.tsx:2513`), **NOT** `.driverId`. As a result, `assignedDriverInfo?.driverId` is always `undefined`, so **no FCM push is ever sent to the Android driver** when a passenger taps a Quick Message or Quick Reply!
2. **Missing `Authorization: Bearer <idToken>` Header on `/api/chat-push`:**
   - `server.ts:9272` protects `POST /api/chat-push` with `requireAuth`.
   - The following web callers invoke `fetch("/api/chat-push", ...)` with ONLY `"Content-Type": "application/json"` and **no `Authorization` header**, silently failing with `401 Unauthorized`:
     - `src/components/passenger/PassengerBooking.tsx` lines `625`, `2233`, `2450`
     - `src/components/driver/RideChat.tsx` lines `91`, `129`, `159`
     - `src/components/driver/DriverTerminal.tsx` lines `2795`, `2982`, `3113`, `3658`, `3687`
     - `src/components/anyroller/DispatchEngine.tsx` line `300`

**Required Implementation:**
Create or reuse an authenticated helper in the web client:
```ts
const token = await user.getIdToken();
await fetch("/api/chat-push", {
  method: "POST",
  headers: {
    "Content-Type": "application/json",
    Authorization: `Bearer ${token}`,
  },
  body: JSON.stringify({
    recipientId: assignedDriverInfo.uid, // <-- MUST be .uid, NOT .driverId!
    title: "New Message from Passenger",
    body: text,
    rideId: currentRideId,
    type: "chat",
    channelId: "ride_chat_updates",
  }),
});
```
Apply the `Authorization: Bearer ${token}` header to **all** `/api/chat-push` call sites listed above, and change `assignedDriverInfo?.driverId` → `assignedDriverInfo?.uid` at `PassengerBooking.tsx:624, 629, 2232, 2237`.

---

### P0-5: Handle `status === "rider_abandoned"` in `PassengerBooking.tsx`

**Current Bug (Verified at `PassengerBooking.tsx:2650-2675` & `rideLifecycleCommands.ts:279`):**
When an Android (or Web) driver completes the 2-step **Passenger Abandoned** flow (`POST /api/rides/complete` with `action: "abandonment"`), the server updates `ride_requests/{rideId}` to `status: "rider_abandoned"` and records `abandonmentFee` / `pendingCharges` / optional `paymentUrl`.
`PassengerBooking.tsx` currently handles `completed`, `cancelled`, `awaiting_payment`, and `awaiting_cash_confirm`, but has **no branch for `data.status === "rider_abandoned"`** — leaving the passenger stuck on the active-trip map screen indefinitely.

**Required Implementation (`src/components/passenger/PassengerBooking.tsx`, right after the `cancelled` handler around line 2673):**
```ts
if (data.status === "rider_abandoned") {
  setCompletedRideData({ ...data, id: currentRideId, isAbandoned: true });
  setStep("receipt"); // Or show a dedicated Abandonment Fee / Settlement notice
  setCurrentRideId(null);
  setAssignedDriverInfo(null);
  lastSoundStatusRef.current = null;
  hasTriggeredTipModalRef.current = false;
  setShowTipModal(false);
  toast.warning(
    data.abandonmentFee
      ? `Trip ended due to passenger abandonment. A £${Number(data.abandonmentFee).toFixed(2)} fee was applied.`
      : "This trip was closed by the driver due to passenger abandonment."
  );
  // Clear cached booking state & revoke driverId from passenger live_tracking
  localStorage.removeItem("passenger_temp_pickup");
  localStorage.removeItem("passenger_temp_dropoff");
  localStorage.removeItem("passenger_temp_comments");
  localStorage.removeItem("passenger_temp_pickup_coords");
  localStorage.removeItem("passenger_temp_dropoff_coords");
  localStorage.removeItem("passenger_temp_stops");
}
```

---

### P0-6: Wake Backgrounded Android Drivers from Backend Fairness Dispatch Worker (`server.ts:1281-1297`)

**Current Bugs (Verified at `server.ts:1281-1297`):**
1. When the background fairness dispatch worker assigns `bestDriver` (`status: "offered"`, `assignedDriverId: bestDriver`), it does **not** call `dispatchAuthoritativeFcmPush` (`src/server/rideOfferDispatch.ts`). If the Android Driver app is backgrounded or screen-locked, the driver will NOT wake up with the urgent ringtone/heads-up offer notification.
2. Line 1293 calls `db.collection("driver_status").doc(bestDriver).update({ pendingRideId: rideDoc.id })`, which throws `NOT_FOUND` if a driver's `driver_status` doc was deleted or not yet created.

**Required Implementation (`server.ts:1281-1297`):**
```ts
if (bestDriver) {
  const nowMs = Date.now();
  const offerTimeoutMs = (cachedRides?.dispatchTimeoutSeconds || 15) * 1000;
  const expiresAtMs = nowMs + offerTimeoutMs;

  await rideDoc.ref.update({
    status: "offered",
    assignedDriverId: bestDriver,
    offerExpiresAt: new Date(expiresAtMs).toISOString(),
    dispatchAttempts: admin.firestore.FieldValue.increment(1),
    updatedAt: admin.firestore.FieldValue.serverTimestamp(),
  });

  // Use .set(..., { merge: true }) instead of .update() to prevent NOT_FOUND crashes
  await db.collection("driver_status").doc(bestDriver).set(
    {
      pendingRideId: rideDoc.id,
      updatedAt: admin.firestore.FieldValue.serverTimestamp(),
    },
    { merge: true }
  );

  // Send high-priority FCM push matching Android AnyRollerMessagingService.kt payload keys
  const fareNum = Number(ride.fareEstimate ?? ride.estimatedFare ?? 0);
  const fareLabel = Number.isFinite(fareNum) && fareNum > 0 ? `£${fareNum.toFixed(2)}` : "Fare est.";
  const pickupShort = String(ride.pickupAddress || "Nearby Pickup").slice(0, 80);
  const dropoffShort = String(ride.dropoffAddress || "Destination").slice(0, 80);

  void dispatchAuthoritativeFcmPush(db, getFirebaseMessagingClient(), {
    recipientId: bestDriver,
    title: ride.isPriority ? "Priority Ride Offer" : "New Ride Offer",
    body: `${fareLabel} • ${pickupShort} -> ${dropoffShort}`,
    channelId: RIDE_OFFER_CHANNEL_ID, // "ride_offers_urgent"
    eventType: "ride_offer",
    data: {
      type: "ride_offer",
      rideId: rideDoc.id,
      pickupAddress: pickupShort,
      dropoffAddress: dropoffShort,
      pickupLat: String(ride.pickupLat ?? ""),
      pickupLng: String(ride.pickupLng ?? ""),
      dropoffLat: String(ride.dropoffLat ?? ""),
      dropoffLng: String(ride.dropoffLng ?? ""),
      fareEstimate: String(fareNum || ""),
      surgeMultiplier: String(ride.surgeMultiplier ?? 1),
      vehicleCategory: String(ride.carCategory || ride.vehicleCategory || "standard"),
      isPriority: String(Boolean(ride.isPriority)),
      isPetFriendly: String(Boolean(ride.isPetFriendly)),
      offeredAtMs: String(nowMs),
      expiresAtMs: String(expiresAtMs),
    },
  }).catch((err) => console.error("[Dispatch] FCM offer push failed:", err));
}
```
> **Note:** Also check `server.ts:1313` (expired offer cleanup) — replace `.update(...)` on `driver_status/{assignedDriverId}` with `.set(..., { merge: true })` for the same crash safety, and ensure the worker respects `ride.declinedDriverIds` (if present) so it doesn't immediately re-offer a ride to a driver who just declined it.

---

## Priority 1 (P1) — High-Value Backend & Rules Enhancements

### P1-1: Server-Authoritative Push Notifications on Ride Transitions & Completion (`server.ts`)
Currently, `POST /api/rides/accept` and `POST /api/rides/cancel` call `notifyRideCounterpartyPush`, whereas `POST /api/rides/transition` (`server.ts:4755`) and `POST /api/rides/complete` (`server.ts:4775`) do **not**.
Add `notifyRideCounterpartyPush` inside `server.ts` after successful transitions/completions:
- `action === "arrived"` → Push passenger: `"Driver Has Arrived"`, `"Your driver is outside at the pickup point."` (`eventType: "ride_arrived"`).
- `action === "in_progress"` → Push passenger: `"Trip Started"`, `"Your journey is now in progress."` (`eventType: "ride_started"`).
- `action === "stop_progress"` → Push passenger: `"Stop Completed"`, `"Heading to your next destination."` (`eventType: "ride_stop_progress"`).
- `complete` (`action === "qr_pending"`) → Push passenger: `"Payment Link Ready"`, `"Please complete payment for your trip."` (`eventType: "ride_payment_required"`).
- `complete` (`action === "cash_report"`) → Push passenger: `"Confirm Cash Payment"`, `"Please confirm the cash fare paid to your driver."` (`eventType: "ride_cash_confirm"`).
- `complete` (`action === "auto_card"` or `cash_finalize`) → Push passenger: `"Trip Completed"`, `"Thanks for riding with AnyRoller! Your receipt is ready."` (`eventType: "ride_completed"`).
- `complete` (`action === "abandonment"`) → Push passenger: `"Trip Closed — Abandonment"`, `"Your driver closed the trip due to abandonment."` (`eventType: "ride_abandoned"`).

### P1-2: Add `POST /api/rides/decline` Endpoint for Instant Re-Dispatch
Currently, when a driver declines an `"offered"` ride, `firestore.rules:466` prevents the driver from clearing `assignedDriverId` directly, so the passenger waits out the remaining 0–15s `offerExpiresAt` timeout before the next driver is offered the ride.
Add `POST /api/rides/decline` (`requireAuth`):
- Verifies `rideData.status === "offered" && rideData.assignedDriverId === caller.uid && !rideData.driverId`.
- Atomically updates `ride_requests/{rideId}`:
  - `status: "pending"`
  - `assignedDriverId: FieldValue.delete()`
  - `offerExpiresAt: FieldValue.delete()`
  - `declinedDriverIds: FieldValue.arrayUnion(caller.uid)`
  - `updatedAt: FieldValue.serverTimestamp()`
- Updates `driver_status/{caller.uid}`: clears `pendingRideId` and increments `consecutiveDeclines`.

### P1-3: Support `live_eta` and `stacked_delay` Actions in `POST /api/rides/transition`
Because `firestore.rules:466` limits direct driver updates on `ride_requests/{rideId}` to `['status', 'location', 'updatedAt']`, drivers cannot directly write `liveEtaSeconds`, `durationMinutes`, or `stackedDriverDelay` (which `PassengerBooking.tsx:2950` reads to display accurate ETA for stacked rides).
Add optional `action: "update_eta"` to `executeTransitionRideCommand`:
- Validates caller is `driverId` and ride is in `accepted | arrived | in_progress`.
- Accepts bounded numeric `liveEtaSeconds` (0..14400) and/or `stackedDriverDelay` (0..60) and writes them authoritatively.

### P1-4: Add `POST /api/rides/rate-passenger` for Driver → Passenger Reviews
Currently `ride_reviews` only permits passenger-authored reviews (`passengerId == auth.uid`). Add a server-authoritative `POST /api/rides/rate-passenger` endpoint so the Android Driver app's post-trip passenger rating (1–5 stars + tags/comment) is durably persisted to `passenger_reviews/{rideId}` and updates the passenger's rolling average rating on `users/{passengerId}`.

### P1-5: Verify `firestore.rules` for `live_tracking/{docId}` (Main Repo Only)
Verify `firestore.rules:503-537` in the main platform repo:
1. **Queued/Stacked passenger visibility (optional):** In `allow get, list`, add:
   ```
   resource.data.get('queuedPassengerId', '') == request.auth.uid
   ```
   so a passenger whose ride is accepted as a stacked (2nd) ride can still see the driver's live map position while the driver finishes ride #1.
2. **Passenger GPS updates after `driverId` is stamped:** Confirm lines `527-530` remain intact:
   ```
   (
     resource.data.get('passengerId', '') == request.auth.uid &&
     request.resource.data.get('passengerId', '') == request.auth.uid
   )
   ```
   Because this branch does not block the existing `driverId` field, the passenger browser can continue calling `setDoc(doc(db, "live_tracking", user.uid), { passengerId: user.uid, lat, lng, updatedAt, isPassenger: true }, { merge: true })` without `permission-denied` even after `executeAcceptRideCommand` stamps `driverId` onto `live_tracking/{passengerId}`.

### P1-6: Two-Way Spoken Ride Chat Read-Aloud & Arrival Outside Sound (`PassengerBooking.tsx`)
The Android Driver app now reads every incoming passenger message aloud hands-free (respecting the driver's Mute Voice toggle) and plays a confirmation chime + voice alert when pressing **Arrived Outside**.

On the Passenger Web Terminal (`src/components/passenger/PassengerBooking.tsx`):
1. **Arrived Outside sound + speech (already present at lines 2554-2569):**
   - Keep `playSound('notification')`, `navigator.vibrate([300, 150, 300, 150, 500])`, and `window.speechSynthesis.speak(new SpeechSynthesisUtterance("Your driver has arrived outside."))` active when `data.status === "arrived"`.
   - Ensure the `"ride_arrived"` FCM push also plays the system notification sound when the passenger's screen is locked or browser is backgrounded.
2. **Add Spoken Read-Aloud for Incoming Driver Chat Messages (`PassengerBooking.tsx:1769-1805`):**
   - Add a small `const [muteVoiceAlerts, setMuteVoiceAlerts] = useState(false);` toggle (e.g., speaker icon in the active ride header / chat drawer) so passengers can mute spoken messages anytime.
   - Inside the active ride chat `onSnapshot` listener (`collection(db, "ride_requests", currentRideId, "chat")` around line 1777), when a brand-new message arrives from the driver (`latestMsg && latestMsg.id !== lastSpokenChatIdRef.current && latestMsg.senderId !== user.uid`), skip the initial historical batch on mount and speak every new incoming driver message aloud:
   ```ts
   const lastSpokenChatIdRef = useRef<string | null>(null);
   const chatInitializedRef = useRef(false);

   // Inside onSnapshot(q, (snapshot) => { ... }):
   if (!chatInitializedRef.current) {
     chatInitializedRef.current = true;
     lastSpokenChatIdRef.current = latestMsg?.id || null;
   } else if (latestMsg && latestMsg.id !== lastSpokenChatIdRef.current) {
     lastSpokenChatIdRef.current = latestMsg.id;
     if (!muteVoiceAlerts && typeof window !== "undefined" && "speechSynthesis" in window) {
       try {
         const driverFirstName = (assignedDriverInfo?.name || "Your driver").split(" ")[0];
         const cleanText = String(latestMsg.text || "").trim().slice(0, 220);
         const spoken = latestMsg.imageUrl && cleanText
           ? `Photo message from ${driverFirstName}: ${cleanText}`
           : latestMsg.imageUrl
             ? `${driverFirstName} sent you a photo.`
             : cleanText
               ? `Message from ${driverFirstName}: ${cleanText}`
               : "";
         if (spoken) {
           const utterance = new SpeechSynthesisUtterance(spoken);
           utterance.lang = "en-GB";
           utterance.rate = 1.0;
           window.speechSynthesis.speak(utterance);
         }
       } catch (e) {
         console.warn("Passenger chat TTS notice:", e);
       }
     }
   }
   ```
   *(Reset `chatInitializedRef.current = false` and `lastSpokenChatIdRef.current = null` whenever `currentRideId` changes.)*

### P1-7: Keep `users/{driverId}.totalBusinessMileage` & Expense CRUD Synced (`rideLifecycleCommands.ts` + `firestore.rules`)
The Android Driver app now achieves **100% A-to-Z parity** with the web Driver Terminal (`DriverExpenses`, `DriverDocuments`, `DriverEarnings`, `DriverAvailability`, `DriverZones`, `DriverInbox`, `DriverJobs`, `RideChat`, `DriverTerminal`). To keep web and Android tax/mileage dashboards identical:
1. **HMRC Auto-Tracked Mileage (`rideLifecycleCommands.ts`):** When `executeCompleteRideCommand` finalizes a trip (`auto_card`, `cash_finalize`, or `qr_paid`), atomically increment `users/{driverId}.totalBusinessMileage` by `Number(rideData.distanceMiles || 0)` via `FieldValue.increment(...)` (Android falls back to summing `completedRides.distanceMiles` if `totalBusinessMileage == 0`, so server increment ensures lifetime accuracy beyond query window limits).
2. **`driver_expenses/{expenseId}` CRUD (`firestore.rules`):** Confirm authenticated drivers can `create`, `update`, and `delete` their own `driver_expenses` docs (`driverId == request.auth.uid`) across all 7 categories (`Fuel`, `Insurance`, `Maintenance`, `Charging`, `Tolls`, `Car Wash`, `Other`) plus `date`, `amount`, `notes`, `receiptImage`, and `updatedAt`.
3. **Pro Tax / Gold Unlock (`users/{uid}`):** Android checks `proFeaturesEnabled === true || subscriptionType === "driver_gold" || earningsReportExport === true` and invokes `POST /api/create-checkout-session` with `mode: "subscription"` and `metadata: { type: "driver_gold", subscriptionType: "driver_gold", userId }` — matching `DriverExpenses.tsx` verbatim.

---

## Verified Android ↔ Main Platform Contract Matrix

The Android Driver app already implements and expects the following exact contracts — **do NOT rename or break these routes/fields** when updating the main platform:

### 1. Firestore Collections & Named Database
- **Database ID:** `ai-studio-anytrader-44dab8b3-bbc9-4352-b725-2cbe7a1dfd2a`
- **Admin Controls (Real-time observed by Android):**
  - `platform_config/rides` (fares, surge rules, vehicle types, cancellation/wait fees, `maxDailyDriverHours`, `commissionRate`, `fixedTripFee`, `dispatchTimeoutSeconds`)
  - `platform_config/global_tiers` (`providerModels.on_demand_transport.tiers.STANDARD` & `GOLD`)
  - `platform_config/global` (`maintenanceMode`, `maintenanceMessage`, `taxiPortalMode`, `taxiComingSoon`)
- **Driver & Ride Collections:**
  - `users/{uid}` (driver profile, `capabilities`, `vehicleMake`, `vehicleModel`, `vehicleColor`, `vehicleInfo`, `vehiclePlate` / `licensePlate` / `registrationPlate` / `plateNumber`, `totalBusinessMileage`, `proFeaturesEnabled`, `subscriptionType`, `earningsReportExport`, preferences, `verificationDocs`, `earningsGoals`, `weeklySchedule` with custom `startTime`/`endTime`, `requirePasscode`, `muteHeadsUpVolume`, `muteRideOfferAlerts`, `stripeAccountId`, `driverApproved`, `pendingPlatformFees`)
  - `live_tracking/{uid}` (always written with `SetOptions.merge()` by Android so server-stamped `passengerId`/`riderId`/`activeRideId` are preserved; includes `isOnline`, `driverId`, `lat`, `lng`, `heading`, `speed`, `vehicleCategory`, `vehicleCategories`, `isPetFriendly`, `isStackingEnabled`, `isLastJob`, `destinationModeActive`, `homeLat`, `homeLng`, `zoneEnabled`, `zoneMaxDistance`, `dropoffLat`, `dropoffLng`)
  - `live_tracking/{passengerId}` (observed read-only by Android during active rides for passenger live blue GPS dot)
  - `driver_status/{uid}` (Android writes both `online` and `isOnline`, plus `isBusy`, `status`, `lat`, `lng` — compatible with both `server.ts` fairness dispatch and web UI)
  - `ride_requests/{rideId}` + `ride_requests/{rideId}/chat/{messageId}` (Android reads `priorityFee`, `abandonmentFee`, `stops`, `currentStopIndex`, `isModifiedByPassenger`, `liveEtaSeconds`, `stackedDriverDelay`, `riderNotes`, `handshakeCode`, `paymentUrl`)
  - `driver_metrics/{uid}`, `driver_expenses/{expenseId}` (full Create / Edit / Delete with 7 categories & receipt photos), `notifications`, `reported_hazards`, `partners`

### 2. Verified REST API Endpoints (All 32 Routes Confirmed Against `server.ts`)
| Group | Method & Path | Auth |
|---|---|---|
| Health | `GET /api/health`, `GET /api/maintenance/status` | Public |
| Account & GDPR | `POST /api/account/accept-terms`, `POST /api/account/sync-expired-docs`, `POST /api/account/gdpr/export`, `POST /api/account/gdpr/delete-account` | Bearer JWT |
| Notifications & WhatsApp | `POST /api/notifications/register-token`, `POST /api/notifications/unregister-token`, `POST /api/chat-push`, `GET /api/notifications/preferences`, `PATCH /api/notifications/preferences`, `POST /api/notifications/whatsapp-activation-link`, `POST /api/notifications/presence`, `PATCH /api/notifications/{id}/read`, `DELETE /api/notifications/{id}` | Bearer JWT |
| Chat Safety | `GET /api/chat/blocks`, `POST /api/chat/report-block`, `DELETE /api/chat/blocks/{targetUserId}` | Bearer JWT |
| Driver Ops | `POST /api/driver/metrics/heartbeat`, `GET /api/rides/demand-zones`, `POST /api/driver/analytics-pulse` | Bearer JWT |
| Ride Lifecycle | `POST /api/rides/accept`, `POST /api/rides/decline` *(P1-2)*, `POST /api/rides/transition` *(incl. `update_eta` P1-3)*, `POST /api/rides/create-trip-payment`, `POST /api/rides/complete`, `POST /api/rides/cancel`, `POST /api/rides/rate-passenger` *(P1-4)* | Bearer JWT |
| Stripe & Billing | `GET /api/driver/stripe-balance/{driverId}`, `POST /api/driver/stripe-payout/{driverId}`, `GET /api/stripe/account-status`, `POST /api/stripe/create-connect-account`, `POST /api/stripe/create-login-link`, `GET /api/driver/fee-settlement-status`, `POST /api/driver/settle-fees`, `POST /api/create-checkout-session`, `POST /api/create-customer-portal-session`, `POST /api/cancel-subscription`, `POST /api/reactivate-subscription` | Bearer JWT |

### 3. FCM Push Channels & Data Keys (`AnyRollerMessagingService.kt`)
- **Urgent Ride Offers Channel:** `ride_offers_urgent` (`IMPORTANCE_HIGH`, Play-Policy-compliant high-priority heads-up banner with `BigTextStyle`, ringtone + vibration, **no** `USE_FULL_SCREEN_INTENT`; automatically suppressed when the app is foregrounded so the in-app Job Offer card renders cleanly without a duplicate OS banner)
  - Expected `data` keys: `type` (`"ride_offer"` | `"new_ride_offer"` | `"stacked_ride_offer"`), `rideId`, `pickupAddress`, `dropoffAddress`, `pickupLat`, `pickupLng`, `dropoffLat`, `dropoffLng`, `fareEstimate`, `surgeMultiplier`, `vehicleCategory`, `distanceMiles`, `offeredAtMs`, `expiresAtMs`.
- **Chat & Ride Updates Channel:** `ride_chat_updates` (`IMPORTANCE_DEFAULT`)
  - Expected `data` keys: `type` (`"chat"` | `"ride_cancelled"` | `"ride_expired"` | `"ride_accepted"` | `"ride_update"`), `rideId`, `title`, `body`.

### 4. Android Full Web-Parity Sync Notes (v2 — Complete A–Z Mirror)
The Android Driver app now mirrors **100% of the Web Driver Terminal (`src/components/driver/*`)** while keeping the live Map Window strictly clutter-free (Owner-Locked transparent `#2563EB` Navigation HUD):
- **Live Cockpit & Navigation:** 3D Head-Up camera (50° tilt, bearing follow) with manual map-drag pause & Recenter/Head-Up toggle, step-by-step live turn-by-turn voice guidance (1000m / 400m / 100m prep + ≤50m double-turn chaining + arrival zoom), cost-capped off-route recalculation (max 3/leg with warning banner), 2-tap Decline→`CONFIRM` on incoming & stacked offers, horizontal `SwipeConfirmButton` on all 4 critical trip actions (`MARK AS ARRIVED`, `START TRIP`, `GO NEXT`, `COMPLETE`), collapsible active trip card, 10s floating incoming chat quick-reply popup + two-way spoken chat read-aloud, fullscreen chat photo lightbox, real-time 3-tier pulsing battery pill, and 1-tap `CANCEL` on 3s hazard countdown.
- **Earnings, Expenses & Tax:** 4-period Earnings (`Today | Week | Month | Year`) + Custom Date-Range Statement + CSV export; Expenses with all 7 categories, Add/Edit/Delete, custom date, Month/Year filters, Category Donut chart, and HMRC Auto-Tracked Business Mileage card; Trip History & My Jobs with Day/Month/Year filters and tap-to-expand full fare breakdown.
- **Documents, Availability, Zones, Inbox & Menu:** Documents Active Vehicle + plate badge + "Book an MOT via AnyTrader"; Weekly Availability Daily Driving Hours cap + custom `HH:mm` start/end hours; Zones inline Home Base editor; Analytics Top Earner priority badge; Inbox tap-to-open detail modal with contextual deep-links (`Open Documents` / `Open Earnings`); Menu accidental-tap confirmation dialogs on all sensitive shift, passcode, and audio toggles.

### 5. Part 2 Industry-Standard Android Cockpit Enhancements (Zero Breaking Backend Changes)
All 15 Part 2 features are implemented natively on Android while keeping the **active ride map strictly clutter-free** and requiring **zero breaking changes** on the backend:
- **Offer Intelligence (Offer Cards Only):** Live `£/hr` & `£/mi` profitability estimator, smart tags (`AIRPORT`, `RAIL STATION`, `LONG TRIP`), and Direction-of-Travel compass pill (`Heading NE • X.X mi` / `Toward Home`).
- **Auto-Launch External Navigation (ON by Default) & Stacked Ride Alerts Over External Maps:** Automatically launches Google Maps or Waze (with multi-stop waypoints) at every stage of the journey — Accept Ride (to pickup), Start Trip (to stops & destination), Multi-Stop progression (`Go Next`), mid-trip passenger destination/stop updates, and Stacked Next Ride pickup activation; toggleable OFF anytime in *Navigation & Cockpit Display* settings. While external navigation is full-screen, AnyRoller tracks true full-screen visibility (`!isInPip && isResumed`):
  - **Incoming & Stacked Offers Over Google Maps / Waze:** Always flips the floating PiP mini-window to an orange `NEXT RIDE • £XX.XX • 14s` alert (`"Tap to Accept"`), speaks `"Stacked next ride offer for £XX.XX"`, and drops down a deduplicated 15s high-priority heads-up notification banner (for both FCM and Firestore offers) that auto-dismisses on accept, decline, cancel, or expiry. After accepting or declining a stacked offer (with Auto-Launch ON), Android seamlessly returns to Google Maps/Waze for the current passenger's remaining drop-off.
  - **Accepted Stacked Ride Cancellation Alert:** If the passenger of an already-accepted queued stacked ride cancels before the current trip finishes, Android detects it via both Firestore and FCM without interrupting the active trip — playing the cancellation alert, vibrating, speaking a UK voice notice (including any cancellation fee credited), showing an in-app notice, and posting a high-priority heads-up notification over Google Maps/Waze.
- **3-Layer External Navigation Ride Info Companion (Visible & Readable Over Google Maps / Waze):**
  1. **Opt-In Floating Ride Info Overlay Card (`SYSTEM_ALERT_WINDOW`, OFF by default):** Toggleable in *2. Navigation & Cockpit Display* with a 1-tap permission shortcut. Renders a draggable full-width dark readable strip over Google Maps/Waze showing Trip Stage, Passenger Name, Fare, 2-line Destination/Stop Address & Postcode, Live UK ETA/Distance, Speed, and Unread Chat indicator. Supports 1-tap **Expand** (Rider Notes, direct Call, jump directly to Chat, Open Full Controls/Slider), 1-tap **Minimize** to a corner bubble, and **Urgent Offer Mode** (pops open for stacked/incoming offers with direct 1-tap `ACCEPT` & `DECLINE`). Automatically hides when AnyRoller is full-screen or in Split-Screen, and closes on ride completion.
  2. **Automatic Wide `2.39:1` Picture-in-Picture (PiP) Strip (Zero-Permission Fallback):** Upgraded `Rational(239, 100)` wide strip displaying 2-line readable Stop/Destination Address + Postcode, Passenger + Fare, Live UK ETA/Distance, and urgent orange `NEXT RIDE` stacked offer takeover. Automatically skipped when the Floating Ride Info Overlay is active and permitted so the driver never sees duplicate floating cards.
  3. **Automatic Smart Split-Screen Cockpit Mode (Zero-Permission Full Controls):** When the driver runs Google Maps/Waze on the top half and AnyRoller on the bottom half via Android Split-Screen (`isInMultiWindowMode && !inPipMode`), AnyRoller automatically hides its duplicate Google Map and fills the pane with the live metrics bar + Menu/Hazard/Nav actions + full interactive `ActiveTripSheetCard`, Swipe Slider, Chat, Call, Stacked Offer Banner, Payment QR, and Passenger Review.
- **Cockpit Ergonomics & Display:** Auto-Night / Dark / Daylight high-contrast map theme, Keep Screen Awake (ON by default), and optional Auto-Brightness Boost (OFF by default).
- **Coffee Cup Break Mode (IDLE-Only):** 15m / 30m / Open break pauses incoming offers without stopping location tracking or losing shift streak. Writes `status: "busy", isBusy: true, onBreak: true` to `driver_status/{uid}` (and `status: "busy"` to `live_tracking/{uid}`) until resumed, so existing server dispatch naturally skips the driver during break.
- **Safety, Speed & Fatigue:** Live `mph` readout integrated cleanly inside the Owner-Locked transparent `#2563EB` Navigation HUD with gentle voice/haptic over-speed alert (`Off / 30–70 mph`); 1-Tap Safety Toolkit (live UK GPS address/postcode, Share Live Location with trusted contact, Quick Incident Log, 999 SOS) housed inside the existing Hazard/SOS modal (zero extra map buttons); Smart Fatigue Break Reminder (`Off / 2h–5h`, IDLE & Menu only).
- **Automation, Shift Analytics & Tax OCR:** Live `This Shift` summary (duration, trips, `£/hr`, paid vs. deadhead miles) in Menu & Earnings; opt-in Auto-Accept Mode (OFF by default, min fare £ & max pickup miles); on-device ML Kit Receipt OCR photo scanner in Driver Expenses; and Play-Policy-compliant local 45m & 15m Scheduled Job Reminder alarms (`AlarmManager.setAndAllowWhileIdle`).
- **Logically Grouped Driver Menu & Settings:** Reorganized into 6 operational sections (*1. Shift & Dispatch Controls → 2. Navigation & Cockpit Display → 3. Safety, Audio & Alerts → 4. Vehicle & Service Tiers → 5. Operations & Business → 6. AnyTrader Ecosystem & Account*).
- **Heads-Up Navigation v2 & Strict Cost-Saving Optimizations (Zero Extra API Spend — Further Reduces Directions API Usage):**
  - **Skip `WAITING` Refetch & Single-Call Multi-Stop Basic SKU:** Directions API is never called while parked in `WAITING` (eliminating ~25–33% wasted pickup-arrival calls), and multi-stop trips request up to 10 non-optimized waypoints in **1 single Basic SKU Directions call** (without `departure_time=now` or `optimize:true`) so advancing stops (`Go Next`) reuses the already-fetched multi-leg route at £0 extra API cost.
  - **Road-Accurate Per-Step Polyline + True Segment Off-Route Check:** Decodes per-step polylines from the same Directions response, computes true perpendicular point-to-segment distance, ignores noisy GPS fixes (`accuracy > 35m`), and requires 2 consecutive off-route fixes (`>70m`) with a 12-second cooldown while preserving the hard **3/3 recalc cap per leg** and amber warning banner.
  - **Zero-Cost Live Route Trimming & Countdown:** Locally projects the driver onto the polyline every GPS tick to trim the driven path behind the car and continuously count down remaining UK distance (yards/miles) and ETA in both the Owner-Locked HUD and PiP mini-window.
  - **Maneuver Icon, UK Road Voice & Audio Ducking:** Extracts Google's `maneuver` field from the existing response to render a matching transparent `#2563EB` + white-shadow directional arrow/roundabout icon in the Owner-Locked HUD, announces upcoming turns in natural UK units (*half a mile*, *400 yards*, *100 yards*), and requests transient Android `AudioFocus` (`AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK`) so background music/radio smoothly dips during voice prompts.
  - **Smarter 3D Driving Camera:** Forward lookahead target offset (places car in lower-third above the trip card for 2× road visibility), speed-adaptive zoom (`18.0` <20 mph / `17.2` 20–45 mph / `16.0` >45 mph), low-speed route-bearing snap to stop spinning at traffic lights, and 15-second hands-free auto-resume after manual map drags.
  - *(Note for Web Parity)*: The main web `DriverTerminal.tsx` can optionally mirror the same two cost-saving fixes (skip `WAITING` Directions refetch and perpendicular segment off-route distance) to reduce web Directions API spend by ~30% as well.

---

## Production & Firebase Console Checklist

Before shipping the Android APK connected to the live platform:
1. **Firebase Console → Project `anytradercombined` → Android App `com.anyroller.driver`:**
   - Register **both** the Debug SHA-1/SHA-256 and Play App Signing Release SHA-1/SHA-256 certificates so Google Sign-In (`CredentialManager`) succeeds on release builds.
   - Confirm `google-services.json` in `app/google-services.json` matches the `com.anyroller.driver` OAuth client ID and API key.
2. **Google Cloud Console (Maps & Places):**
   - Ensure **Maps SDK for Android** and **Directions API** are enabled on the Maps API key configured in AI Studio Secrets (`MAPS_API_KEY`).
   - If using key restrictions, whitelist package `com.anyroller.driver` + its SHA-1 fingerprints.
3. **Backend Base URL & Stripe Return Targets:**
   - Ensure `API_BASE_URL` in the Android build points to the live production Cloud Run URL (not a dev preview URL).
   - Ensure `sanitizeRedirectUrl` on the backend allows the return URLs sent by Stripe onboarding/checkout (`returnTarget: "driver-terminal"`).
4. **Deploy Updated `firestore.rules` (Main Repo Only):**
   - Run existing Firestore rules unit tests in the main repo before deploying (`firebase deploy --only firestore:rules`).

---

## End-to-End Verification Script (Passenger Web ↔ Android Driver App)

Run this live walkthrough after applying the P0 fixes on the main platform:

1. **Go Online & Admin Sync:**
   - Sign in as an approved driver on Android (`com.anyroller.driver`) and tap **Go Online**.
   - Verify `driver_status/{uid}` has `online: true, isBusy: false` and `live_tracking/{uid}` updates GPS every ~5s.
   - Change a surge multiplier or fee in Admin Controls → verify Android fare/demand overlay updates in real time.
2. **Offer Dispatch & Accept (Tests P0-1, P0-2, P0-3, P0-6):**
   - Book a ride on the Passenger Web Terminal (`PassengerBooking.tsx`).
   - Background or lock the Android driver phone → confirm urgent FCM offer wakes the phone (`ride_offers_urgent`).
   - Tap **Accept** on Android → verify `POST /api/rides/accept` returns `200 OK` (not `409`).
   - Verify Passenger Web immediately displays the driver's real **name, vehicle info, plate, phone, rating**, and live moving car marker (no `"Driver" / "Taxi" / "UNKNOWN"`).
   - Verify Android driver map shows the **passenger's live blue GPS dot** without `permission-denied`.
3. **Two-Way Chat & Push (Tests P0-4):**
   - Send a 1-tap Quick Message and a photo from Passenger Web → confirm Android receives the chat message in real time, plays the chat chime, increments the unread badge, and receives an FCM push when backgrounded (no `401` in browser network tab).
   - Send a Quick Reply and photo from Android → confirm Passenger Web receives it immediately.
4. **Full Trip Lifecycle & Dynamic Updates:**
   - Tap **Arrived** on Android → Passenger Web plays arrival alert/TTS and starts the wait-time timer.
   - Verify 4-digit handshake passcode (if enabled) and tap **Start Trip** → Passenger Web transitions to `in_progress`, Android switches to tighter 3.5s/8m GPS tracking.
   - Add a mid-trip stop or change destination on Passenger Web → verify Android immediately refreshes route, stop chips, and updated fare.
   - Advance stops and complete trip via **Auto-Card**, **QR Payment**, and **Cash Confirmation** → verify Passenger Web transitions to the receipt screen and driver earnings settle cleanly.
5. **Abandonment Flow (Tests P0-5):**
   - Start a test ride and trigger 2-step **Passenger Abandoned** on Android → verify Passenger Web transitions cleanly out of the active ride screen and displays the abandonment notice/fee.
6. **Stacked Ride Flow (Tests P0-6):**
   - While `in_progress` on Ride A with Stacking enabled, accept Ride B → verify Passenger A keeps live GPS tracking until Ride A finishes, and Passenger B's live tracking activates immediately once Ride A completes.

---

## Master Handover Spec Sync Status (`ANDROID_DRIVER_APP_MASTER_HANDOVER_SPEC.md`)

All 5 workstreams from the main platform's `ANDROID_DRIVER_APP_MASTER_HANDOVER_SPEC.md` are fully synced in the Android Driver app:

1. **Workstream 1 (Dispatch Parity & Eligibility):** Canonical 7 vehicle tiers (`standard`, `electric`, `executive`, `luxury`, `6seater`, `8seater`, `wav`) with automatic legacy migration (`mpv→6seater`, `van→8seater`, `vip→luxury`); Matching Terminal Eligibility guardrail across pending stream, FCM offers, and Auto-Accept (+ optional Min £/hr, Multi-Stop, Only Toward Home filters); Break-mode GPS sync (`onBreak`, `status="busy"`, `lastHeartbeatAtMs`); stacked accept preserves Ride A drop-off; zero direct `ride_requests` writes (`claimOfferedRideTransaction` removed); instant `<1s` timeout rollover via `POST /api/rides/decline`.
2. **Workstream 2 (Stripe Connect Zero-Money-Loss Payment Hardening):** Full `sessionId`/`checkoutSessionId`/`fallbackToQr`/`verifiedByStripe`/`dispatchPaused` DTO parity; `POST /api/rides/{rideId}/verify-payment`; fixed `auto_card` 3DS/SCA → QR fallback handling and `PaymentHandshakeCard` 3DS retry loop; `"CHECK / CONFIRM PAYMENT"`, `"Switch to Cash"`, `"Back / Cancel Cash Confirmation"` (`cancel_cash_confirm`), and `sync_wait` transitions; `chargesEnabled`/`payoutsEnabled` Stripe verification gating; £50 cash-fee cap dispatch-paused warning banner.
3. **Workstream 3 (Pricing Parity & £50 Max Tip Cap):** Strictly clamped `tipAmount` (`0..min(50.0, maxTipGbp)`, 0% commission); live `platform_config/rides` fields (`petFee`, `maxTipGbp`, `freeWaitMinutes`, `driverWaitTimeLimitMins`, `abandonmentFee`, `maxPendingPlatformFeesGbp`, `allowMidJourneyEdits`); Priority, Pet Friendly, and dynamic Abandonment fee display across payment, review, and job history breakdowns.
4. **Workstream 4 (Real-Time Pre-Journey & Mid-Journey Sync):** Explicit `ride_journey_updated` and `ride_tip_added` FCM handlers; monotonic `lastSeenJourneyRevision` & `lastSeenTipAmount` tracking (removed `isModifiedByPassenger` loop); immediate Directions cache/throttle invalidation keyed by `journeyRevision` + `stopsSig`; 14-second auto-dismissible amber notice with signed `fareDeltaGbp` + updated fare and UK TTS announcements.
5. **Workstream 5 (Rich Offer Badges & Zero-Clutter Lock):** `⚡ PRIORITY`, `🐾 PET (+£3.00)`, `📍 N STOPS`, friendly vehicle tier (`⚡ ELECTRIC`, `6-SEATER`, `8-SEATER`, `♿ WAV`), passenger rating, and `AUTO CARD` / `QR / CARD` / `CASH` badges on the in-app offer sheet, stacked banner, and floating navigation overlay while preserving the owner-locked transparent `#2563EB` Heads-Up Navigation HUD.

---

## Latest Android Driver App Updates & Main Web App / Roller Terminal Sync Handover (v3 — Payment Resilience, Stacked Handoff & Stripe Fee Audit)

This section documents all recent upgrades implemented in the **Android Driver App (`com.anyroller.driver`)** and specifies every corresponding **check, safeguard, and parity enhancement** for the Main Web App agent (`server.ts`, `src/server/*`, Admin Portal, `PassengerBooking.tsx`, and `DriverTerminal.tsx`).

### A. Summary of New Features & Fixes Completed on Android Driver App

1. **Real-Time Admin Portal Sync Hardening:**
   - **Maintenance Mode Guard:** `SessionViewModel` now prevents live `users/{uid}` updates from overriding an active `platform_config/global.maintenanceMode == true` gate.
   - **Live Terms Version Enforcement:** Android parses `driverTermsVersion` / `currentTermsVersion` / `termsVersion` / `legalTermsVersion` live from `platform_config/global` and enforces re-acceptance in real time when Admin bumps the terms version.
2. **UK PHV 5-Document Compliance & Reminder Suite (`DocumentCompliance.kt`, `DocumentExpiryReminderReceiver.kt`, `DocumentReminderBanner.kt`):**
   - Evaluates all 5 required UK PHV documents (missing, rejected, expired, or expiring within 28 days).
   - **Once-per-24h Dismissible Banner:** Shown at most once per 24 hours on Idle Home & Menu, dismissible via `(X)` (persisted in `DriverPreferencesStore`).
   - **Play-Compliant Local Expiry Alarms:** Inexact alarms (`AlarmManager`) at 28 / 14 / 7 / 1 / 0 days before expiry + once-per-24h urgent notification deep-linking directly to the Documents upload screen.
   - **Direct Upload on Verification Pending Gate:** Drivers waiting for approval can upload/re-upload documents directly from the pending gate screen.
   - **Go-Online Compliance Warning Dialog:** Prompts drivers with missing/expiring/rejected documents before going online (with 1-tap jump to Documents or "Continue Online").
3. **Split Voice Read-Out & Alert Chime Controls (`VoiceAlertSection`):**
   - Separated **Alert & Notification Chimes** (`!muteRideOfferAlerts`) from **3 independent Voice Read-Out toggles** in *Menu → Safety, Audio & Alerts*:
     1. **Ride & Trip Voice Alerts** (`voiceRideAlertsEnabled`) — offers, journey updates, tips, arrival/speed/fatigue announcements.
     2. **Chat Message Read-Aloud** (`voiceChatReadAloudEnabled`) — hands-free spoken incoming passenger messages.
     3. **Turn-by-Turn Navigation Voice** (`voiceNavigationEnabled`) — spoken road guidance.
   - Toggling any voice section OFF immediately stops active TTS speech (`stopSpeaking()`) while preserving default alert chimes if chimes remain ON.
4. **Drop-Off Payment Settlement & Real-Time Resilience Suite (`DriverTerminalViewModel.kt`, `ActiveRideOverlays.kt`):**
   - **Preserves 100% of built-in backend actions:** `auto_card`, `qr_pending`, `qr_manual_close`, `cash_report`, `cash_finalize`, `abandonment`, `verifyRidePayment`.
   - **Manual QR Fallback on Failed Auto-Card:** Exposes **Generate Stripe QR Code** (`POST /api/rides/create-trip-payment` → `qr_pending`) and **Switch to Cash** directly on `PaymentHandshakeCard` if `auto_card` fails without returning a QR URL.
   - **Offline Signal Queue & Auto-Retry:** If drop-off or settlement occurs offline (`!isNetworkConnected` or network `IOException` / `httpCode == 0`), Android locks final `paidWaitSeconds` and queues the pending settlement (`AUTO_CARD`, `CREATE_AND_SYNC_QR`, `QR_MANUAL_CLOSE`, `VERIFY_QR`, or `CASH_SUBMIT`), shows an amber **"No Signal — Will Auto-Retry When Back Online"** banner, and automatically retries the exact pending action once `NetworkMonitor` reconnects.
   - **1-Tap "Send Link" (SMS / WhatsApp / Android Share Sheet):** Alongside **Open Link**, drivers can share the Stripe Checkout URL (`paymentQrUrl`) directly to the passenger or a third-party payer via zero-permission `Intent.ACTION_SEND`.
   - **1-Tap "Unable to Pay / Log Unpaid Fare (£0)" Escape Hatch:** Modal with quick reason chips (*"Network / Stripe outage — no cash"*, *"Card declined & passenger has no cash"*, *"Passenger left without paying"*) + optional note. Cleanly routes through `cash_report` (`cashCollected = 0.0`) → 45s `awaiting_cash_confirm` → `cash_finalize` (`forceComplete = true`, `cashCollected = 0.0`, `forceCompleteReason = selectedReason`).
   - **10-Second Background Stripe Verification Polling:** While `rideState == COMPLETED_PAYMENT` with an active `paymentQrUrl` and network connectivity, Android silently polls `POST /api/rides/{rideId}/verify-payment` every 10 seconds so missed Firestore webhooks on patchy 4G still auto-close the trip cleanly.
5. **Stacked Ride Drop-Off, Payment & Review Handoff Fixes:**
   - **No Snap-Back During Settlement:** Firestore snapshots showing `status == "in_progress"` no longer kick the driver out of `PaymentHandshakeCard` (or overwrite local Cash switch) during cash, offline, or failed-card settlement.
   - **Clean Review Lock Before Promoting Ride B:** While rating Passenger A on `REVIEW`, Ride B stays parked in `queuedStackedRide` (preventing premature Ride B chat read-aloud / GPS binding and guaranteeing the CTA reads **"DONE — START NEXT QUEUED RIDE"**).
   - **Webhook + "Last Job" Guard:** Stripe QR webhook completion now checks `nextQueuedRide == null` before stopping GPS / marking the driver Offline for `lastJob`.
   - **Instant Route & Binding on Ride B Promotion:** Tapping **Done** on Review immediately reconciles Ride B, binds chat + passenger GPS, and forces an immediate Directions route fetch to Ride B's pickup.
6. **5-Second High-Contrast Top Payment Confirmation Pop-Up Banner (`DriverTerminalScreen.kt`):**
   - Pure **white background** with **bright green text, checkmark icon, border, and 5-second countdown bar** (`PaymentSuccessBannerGreen` `#00B85C`) on successful payment — and amber on white (`#D97706`) if an unpaid balance was logged.
   - Triggers on both API completion (`finishIntoReview`) and Firestore Stripe QR webhook completion, showing **"Payment Received • Deposited to Stripe"**, **Total Fare**, **Your Payout**, and any **Tip**.
   - Rendered at the root `Scaffold` overlay level so it stays visible for the full 5 seconds across Review, Idle Map, AND immediately promoted Stacked Rides.

---

### B. Required / Recommended Main Web App & Roller Terminal Sync Actions

Please inspect and implement the following items in the main web repository so the backend, Admin Portal, Passenger Web Terminal, and Web Driver Terminal stay 100% synchronized with the Android Driver App:

#### 1. Backend Payment Idempotency & Resilience Safeguards (`server.ts` / `rideLifecycleCommands.ts`) — **HIGH PRIORITY**
Because Android now automatically retries offline drop-off requests upon reconnect AND polls `verify-payment` every 10s while a QR checkout is open, please verify and harden these backend endpoints:
- **Idempotency on `POST /api/rides/complete` (`action: "auto_card"`):**
  - If the ride is already `status === "completed"` or `paymentStatus === "paid"`, immediately return `200 OK` with the finalized ride breakdown instead of creating a second Stripe `PaymentIntent` or throwing `409`.
  - Pass a deterministic Stripe `idempotencyKey` (e.g., `` `ride-autocard-${rideId}-${finalFarePence}` `` or stored `paymentIntentId` check) when calling `stripe.paymentIntents.create(...)` so a network drop right after Stripe captures cannot cause a double charge on Android's auto-retry.
- **Idempotency on `POST /api/rides/create-trip-payment`:**
  - If an open/unexpired Stripe Checkout Session (`checkoutSessionId` + `paymentUrl`) already exists on `ride_requests/{rideId}` for the same fare/wait/tip, return the existing session URL rather than spawning duplicate Stripe Checkout links on retry.
- **Rate-Limit & Lightweight Check on `POST /api/rides/{rideId}/verify-payment`:**
  - Android now calls this silently every **10 seconds** while a QR link is displayed (stopping as soon as the trip completes, cancels, or switches to cash).
  - Verify this route is **excluded from aggressive global 429 rate limits** (or allows ≥12 req/min per driver), returns fast when Firestore already shows `paid`/`completed`, and safely handles simultaneous webhook + poll completion without double-crediting earnings, double-incrementing `totalBusinessMileage`, or double-deducting `pendingPlatformFees`.
- **Verify `cash_report` (`cashCollected = 0.0`) → `cash_finalize` (`forceComplete = true`, `forceCompleteReason`):**
  - Confirm that Android's new **Unable to Pay / Log Unpaid Fare (£0)** escape hatch works smoothly end-to-end:
    1. `cash_report` with `cashCollected: 0` sets `status: "awaiting_cash_confirm"` and prompts the passenger on `PassengerBooking.tsx` for 45 seconds.
    2. After 45s (or if passenger confirms), `cash_finalize` with `cashCollected: 0`, `forceComplete: true`, and `forceCompleteReason` logs the unpaid fare cleanly on the passenger's debt/pending-charges ledger (and does NOT wrongly penalize the driver's cash-fee ledger for £0 collected if policy says unpaid passenger debt is recovered from the passenger).
- **Stacked Ride Safety inside `POST /api/rides/complete` & Stripe Webhook:**
  - Confirm that when Ride A completes while the driver has `queuedRideId` (Ride B) in `driver_status/{uid}` / `live_tracking/{uid}`, the backend does **NOT** mark the driver `offline` (even if `lastJob == true`) and does **NOT** erase `queuedRideId` / `queuedPassengerId` before the driver starts Ride B.

#### 2. Admin Portal & `platform_config/global` Sync
- Verify Admin Portal writes `driverTermsVersion` (or `currentTermsVersion` / `termsVersion`) to `platform_config/global` whenever Terms & Conditions are updated so Android immediately enforces re-acceptance.
- Verify Admin approval/rejection of driver documents updates `users/{uid}.verificationDocs` (status, `expiryDate`, `rejectionReason`) cleanly so Android's 5-document compliance evaluator, 24h banner, and expiry alarms stay in exact real-time sync.

#### 3. Passenger Web Terminal (`src/components/passenger/PassengerBooking.tsx`) Sync
- Confirm that whenever a ride transitions to `awaiting_payment` or `payment_pending` (including after a 3DS/SCA `auto_card` fallback OR after a driver taps Android's new **Generate Stripe QR Code** button), `PassengerBooking.tsx` immediately surfaces a prominent **"Pay Now"** button opening `data.paymentUrl` so passengers don't even have to scan the driver's phone screen if their own app is open.
- Confirm `PassengerBooking.tsx` handles `awaiting_cash_confirm` cleanly when `reportedCashCollected === 0` (from Android's **Unable to Pay / Log Unpaid Fare (£0)** flow).

#### 4. Web Driver Terminal (`src/components/driver/DriverTerminal.tsx`) Parity Enhancements (Recommended)
To keep Web drivers in 1:1 parity with Android drivers:
- Mirror the **5-second white-background / bright-green top Payment Confirmation Pop-Up Banner** (floating over Review, Idle Map, and promoted Stacked Rides so drivers know at a glance their fare was received & deposited to Stripe).
- Mirror the **1-tap "Unable to Pay / Log Unpaid Fare (£0)"** quick-reason dialog and **10s background Stripe QR verification polling** on the Web Driver Terminal's payment handshake card.
- Mirror the **Split Voice Read-Out vs. Alert Chimes** toggles if web drivers request independent voice/chime controls.
- Mirror the **Stacked Ride `REVIEW` Lock** so `DriverTerminal.tsx` keeps Ride B parked in `queuedStackedRide` until the web driver taps Done on Review.

---

### C. Stripe Connect Platform Commission Fee & Deposit Audit (For Main Backend Agent Investigation)

The owner requested an investigation into **what actually happens to the platform commission fee in Stripe Connect** (whether fees accumulate in the Platform Stripe account balance vs. transferring per individual transaction, and whether any safeguards or admin visibility enhancements are needed).

Because the Android workspace does not contain the web backend's `server.ts`, **the Main Web App Agent MUST inspect the following in `server.ts` and report/harden any gaps**:

1. **Audit Charge Architecture (Destination Charges vs. Direct Charges vs. Separate Charges & Transfers):**
   - Inspect `POST /api/rides/complete` (`auto_card`), `POST /api/rides/create-trip-payment` (Stripe Checkout), and the Stripe webhook handler in `server.ts`.
   - **Check who pays Stripe's card processing fee** (e.g., ~1.5% + 20p for UK cards, higher for international/Amex):
     - If using **Destination Charges** (`transfer_data: { destination: driverStripeAccountId }` + `application_fee_amount`): Stripe deducts the **entire card processing fee from the Platform's `application_fee_amount`**! On low-fare rides (e.g., £5–£7 fare with 15% commission = £0.75–£1.05), Stripe's fee + fixed 20p can wipe out or exceed the platform commission unless `application_fee_amount` includes a minimum floor or uses Direct Charges / `on_behalf_of`.
     - If using **Direct Charges** (created with `{ stripeAccount: driverStripeAccountId }` + `application_fee_amount`): the **driver's Express account** pays Stripe's processing fee, and AnyRoller's Platform Stripe balance receives 100% of `application_fee_amount` net.
   - Verify **tips (`tipAmount`)** have **0% platform commission** in `application_fee_amount` calculation (`rideFinancialResolver` contract: `v2_excl_tip`).

2. **Audit `pendingPlatformFees` Auto-Deduction & Cash Settlement Math:**
   - Confirm how cash-trip commission owed (`users/{uid}.pendingPlatformFees`) is auto-deducted on subsequent card/QR trips:
     - **Safeguard 1 (Cap Check):** Ensure `application_fee_amount` (current trip fee + recovered `pendingPlatformFees`) is strictly clamped below the total charge amount (and leaves driver net >= £0 + 100% of passenger tip) so Stripe never rejects the charge with `application_fee_amount cannot exceed amount`.
     - **Safeguard 2 (Atomic Post-Payment Decrement):** Confirm `pendingPlatformFees` is decremented **ONLY after payment succeeds** (inside the verified `PaymentIntent.status === "succeeded"` response or idempotent Stripe webhook, guarded by a `feesRecoveredApplied: true` flag on the ride doc) — NEVER before payment clears and NEVER twice if both the webhook and Android's 10s `verify-payment` poll run!
     - **Safeguard 3 (`POST /api/driver/settle-fees`):** Confirm manual cash-fee settlement payments go straight into the Platform Stripe account balance and clear `pendingPlatformFees` + lift `dispatchPaused` atomically via webhook / session verification.

3. **Verify Platform Stripe Account → Company Bank Payout Flow & Admin Dashboard Visibility:**
   - **Stripe Standard Behavior:** Platform commission fees (`application_fee_amount` + manual `settle-fees` checkouts) **accumulate in the AnyRoller Platform Stripe account balance** (`Pending` → `Available`, typically 2–3 UK business days). Stripe does **NOT** send individual per-ride bank wires to the company bank account; instead it sweeps accumulated `Available` funds in batched deposits according to **Stripe Dashboard → Settings → Bank accounts and scheduling** (*Automatic Daily/Weekly/Monthly* vs. *Manual Payouts*).
   - **Recommended Admin Portal Enhancements (to confirm with owner):**
     - Add a **Platform Treasury / Stripe Commission Card** in the Admin Dashboard displaying live **Platform Stripe `Available` & `Pending` balances** (`stripe.balance.retrieve()`), recent platform payout history (`stripe.payouts.list()`), total uncollected driver cash `pendingPlatformFees` across the fleet, and (if the owner prefers Manual payouts in Stripe) an Admin-only **"Withdraw Platform Balance to Company Bank"** button with 2-step confirmation & idempotency key.
     - Log a structured **commission ledger entry** per completed ride (`grossFare`, `platformCommission`, `recoveredCashFees`, `stripeProcessingFee`, `netPlatformRevenue`, `driverNetPayout`, `tipAmount`, `stripePaymentIntentId` / `stripeApplicationFeeId`) for clean UK VAT/accounting reconciliation.


