# Beta Play and Live Testing Preparation

## 0.3.7 (24) Open Testing

Test a fresh opt-in and upgrade from the old display-only choice. Confirm a
decline stays off. Use a synthetic existing cart with an unchanged item, a
partial quantity and an unmatched request. No write before Add. Verify the
signed proposed cart, exact SKU and target counts, expiry, stale callbacks,
no duplicate write and the full separate order screen. Use simulated checkout
only. On an enrolled device, verify the cart readback before claiming live success.

## 0.3.6 (23) Open Testing

Check first use, a saved approval, a saved refusal, a different prior provider,
unenrolled and expired access, and returning to the list after an error. No list
goes to an AI service on dismissal. No provider picker, tester code or internal
banner in the Open Testing UI. Only Standard can proceed to a separate cart review.

## 0.3.5 (22) owner-led Open Testing

Verify Standard on upgrade and clean install. For the separate review, check Settings → Help finding items,
enroll the displayed tester code with the developer, select one provider, confirm its disclosure and try a
list. Check that closing a preview makes no cart change, switching away invalidates stale replies, and
the failure reference matches a shopper_review event. Test without and with optional analytics. Never use
real orders for telemetry tests. A sideloaded debug install is not verification of a Play-signed install.

## First tester: assisted basket changes and feedback (December 10, 2026)

These are acceptance checks, not claims of a release. Test on the exact signed-plan build and backend revision intended for Open Testing, with synthetic fixtures first. Do not place orders to obtain a rating screen; exercise confirmed-order and payment-pending cases with fixtures.

Local verification (December 10): The expanded wrong-item report initially left Send partly below the visible area. After selection the control now scrolls Send fully into view without sending or moving keyboard/accessibility focus. On a network-disabled read-only Android emulator all three interactions passed at both 100% and 200% text: dictation fills without submitting and blocks stale cart confirmation; choosing a reason sends nothing until an explicit tap; one rating leaves Done usable. This used synthetic callbacks, not a real microphone/retailer, payment, or order. No physical phone was used. Current-source debug APK SHA-256 81BEA455D19FA47A92D13807A10A6E2FB4D337EB361745A1DAED8E1F02C8B811 (offline test key; not a distribution artifact).

| Shopper action | Required evidence |
| --- | --- |
| Review a basket without changes | The first full suggestion, with a pseudonymous basket ID, is distinguishable from an accepted correction. Zero measured changes is different from missing events, absent consent or a failed upload. |
| Type or dictate a change, e.g. “remove the bread” | Draft and real cart are untouched until their respective confirmations. Unrelated products, units, dietary claims and address survive. Sending or retrying is not a committed edit. Compare the initial review with the actually accepted new review. |
| Reject, cancel, repeat or lose a correction request | No duplicate events or cart writes. Preserve original wording; refresh a superseded signed plan. An expired proof, changed address/cart or ambiguous target cannot authorise a write. |
| Report a wrong product, size or quantity | Link the report to the exact reviewed line and revision. Display failure if it was not saved. An explicit report by itself must not count as replacing a product. |
| Rate an order | Offer one optional labelled thumbs-up/down interaction after a **confirmed order**, never for a pending payment, opening checkout or a verified cart alone. A cart-only rating, if offered, is labelled and reported separately. |
| Turn private diagnostics on, off or let them expire | Enrolled test installation and backend-bound shopping connection, explicit time-limited consent, no default capture for other installs. Exercise revocation, expiry, deletion, offline/retried delivery and non-enrolled denial. No grocery words, SKU, address, audio, payment or authentication data in Analytics, Crashlytics, Ads or ordinary service logs. Private detail must be limited to allowed shopping fields. |

Log first-try **whole-basket** acceptance and eventual acceptance separately. The owner's upload floor is at least 90% of representative unseen basic baskets (18/20); 19/20 remains the engineering target. No cherry-picking a passing panel, waiver of known unsafe selections, or substituting pass counts from unit tests for shopper outcomes. State explicitly when there has been no hosted/physical proof.

## Live release preflight — 3 November 2026, 21:15 IST

Play readback: Open Testing `beta` is completed at version 21; internal draft
version 3; alpha and production empty. Versions 3 and 15–21 are present; local
21 is unavailable and 22 unreserved, so recheck. The local AAB is 11,330,495
bytes, SHA-256
`64FE1341D784101084238A2AFE48FF40857B01116CA9DF89ABDA0AA72724681E`; its
decoded manifest is `live.betaapp.android`, `0.3.4`/21, target 36. Signed
`lintRelease`/`bundleRelease` passed in 91 seconds (0 lint errors, 110
warnings); endpoint asset and retired permission/provider/AD-ID/DEX checks
passed. Local upload-key match is not a fresh Play certificate check.

Both locale listings match Play; 24 screenshots and two graphics match October
4 assets. A new candidate needs final-build captures and a new version.
The live policy remains the October 4 version; recovery/fulfillment wording in
the local November 3 draft is candidate-only and needs publication/readback
before upload.
Context/V2 remain OFF; release intent is OFF/Gemini; DeepSeek/OpenAI are
development/test only. Public provider expansion needs updated consent,
listing, privacy and provider disclosures. Do not claim a Data Safety change
or remove the legacy-policy section. Qualification is held: no new
whole-basket result or owner background-policy decision. Unit tests: 2,287
pass/15 skip; scoped emulator: 37 pass/3 skip. 18/18 exposed phone preparations
are not basket qualification; SIGKILL dirty recovery is narrow only. No
upload, commit or public changes. See
`docs/INTENT_SYSTEM_REVIEW_OCT29.md` for details.

## Qualification checkpoint — 28 October 2026

This checkpoint covers the current incremental source only; that source release
has not been submitted. No current Play or Cloud state was queried or changed.
The 4 October version 21 upload, approval and track notes below are historical
evidence, not current Play proof.

Before submitting this source, reauthenticate Cloud and verify the hosted
backend URL/health and current intent behavior. Run the new hosted qualification
set: at least 95/100 usable whole baskets and 19/20 usable long baskets, plus
current catalogue qualification at 95% or better. Complete the physical-phone
cart-only suite and stop after verified cart readback. Build and inspect the
final hosted, signed AAB; verify its packaged backend endpoint asset and hash;
then capture screenshots from that exact final build. Finally, read back every
Play track, the current Data Safety form (including purchase-history and
legacy-version coverage), listing and screenshot set before upload. Do not rely
on the 4 October snapshot.

Checkout is enabled source/product behavior and is authorized; that is not
permission to test a live checkout or place an order. Current phone testing
remains cart-only and stops before checkout/payment/order.

## Historical release/testing snapshot — 4 October 2026

Version `0.3.4` (`versionCode 21`) was signed, uploaded, validated and committed
to Play Open Testing. Independent API readback confirmed the bundle hash,
descriptions and all screenshot hashes. Console shows `Changes in review`;
subsequent readback confirmed quick checks finished and the changes are now in
review. Google approval and
tester availability are not yet confirmed; API track status `completed` alone
does not establish distribution. Production was not changed.

Android runtime/source `87585b1` and backend `d6ea016` are on GitHub `main` with
remote readback. Final AAB SHA-256:
`fa35799d6b4031c1939057bfbd9788e9f5b62c35fb5497f8871f49a2bbcd59dc`.
Release lint/bundle passed (zero lint errors, 101 warnings); signing and retired
manifest/DEX gates passed. Full proof and limitations are recorded in
`docs/INTENT_RELEASE_VERIFICATION_2026-10-04.md`.

The privacy policy was published at
`sites/beta-496723/versions/a7873bd0e33e1319`; the live URL returned HTTP 200
and the Gemini consent wording was verified. The reviewed Photos-only Data
Safety CSV was published under owner authority and the API returned `publish=ok`;
fresh Play Console readback showed Photos/videos 0 of 2 selected. Precise location remains declared
because the Android Geocoder implementation may use the network.

Final source checks: 373 Android unit tests passed with one opt-in private replay
skipped; 739 backend tests plus 282 subtests passed. The exact Python 3.9 v11
image passed its Cloud Build test. Normal service traffic is now 100% on
`intent-oct04-v11`; AI remains owner-allowlisted and OFF by default. Physical
synthetic UI checks passed 13/13; six hosted intent examples passed after fixing
the literal tetra-pack spelling guard. Read-only catalogue matches were 3/3,
11/15 and 14/20; this is not full-basket/cart-write success. No cart, address,
checkout, payment or order was mutated during these tests.

Intent quality remains a limited-preview gate, not a general accuracy claim.
The old 20-case confirmation set was source-audited at 19/20 semantically
correct, with only 18/20 review-ready (C05's safe shared-context request was
rejected and C17's dropped certification qualifier was blocked). A separate
v8 20-case source audit was also 19/20 semantically correct; its corrected
saved replay was 19/20 review-ready after the pack guard. These are small,
curated sets and do not establish the 90% target or live-cart accuracy. Keep
the feature off by default and restricted
to owner-approved installation allowlisting. Do not present it as broadly
available or generally reliable.

These facts supersede the September 6 release snapshot below. Build success is
not proof of Play distribution or a completed transaction.

Submitted target: Swiggy-only version `0.3.4` (`versionCode 21`), pending
Google checks/review and verified tester availability. See
`SWIGGY_HISTORY_MATCHING_RELEASE_20260906.md` for historical matching context.

Historical status on 4 October: the submitted build enabled checkout review and
payment handoff, with an independent backend emergency switch. This is not
current Play proof. Reusable Swiggy reviewer access and live-transaction
evidence were separate unresolved risks at that time.

Enabled checkout behavior: Beta shows the full cart, saved address, fees, total
and payment method before payment handoff. UPI stays user-approved in the UPI
app; Beta never collects or stores a PIN, card number or VPA. Cash on delivery
may be returned by Swiggy. Do not run live payment/order tests in this change.

## Hosted backend

- Google Cloud project: `beta-496723`
- Cloud Run service: `beta-backend-staging`
- Region: `asia-south1`
- URL: `https://beta-backend-staging-kvuem5t7mq-el.a.run.app`

Verify the hosted target before phone testing:

```powershell
gcloud run services describe beta-backend-staging --project beta-496723 --region asia-south1 --format="value(status.url)"
curl.exe -s https://beta-backend-staging-kvuem5t7mq-el.a.run.app/health
```

Use Secret Manager for `BETA_BACKEND_API_KEY` and
`BETA_FEEDBACK_API_KEY`. Do not print either value.

## Build and signing

Supported overrides:

- `BETA_BACKEND_DEBUG_URL`, `BETA_BACKEND_RELEASE_URL`
- `BETA_BACKEND_API_KEY`, `BETA_FEEDBACK_API_KEY`
- `BETA_VERSION_CODE`, `BETA_VERSION_NAME`
- `BETA_RELEASE_STORE_FILE`, `BETA_RELEASE_STORE_PASSWORD`
- `BETA_RELEASE_KEY_ALIAS`, `BETA_RELEASE_KEY_PASSWORD`

Run the smallest test first, then the complete release gate:

```powershell
.\gradlew testDebugUnitTest
.\gradlew assembleDebug
.\gradlew assembleDebugAndroidTest
.\gradlew lintRelease
.\gradlew bundleRelease
```

Before upload, inspect the release merged manifest and fail the release if it
contains any of these:

```text
SYSTEM_ALERT_WINDOW
FOREGROUND_SERVICE_MEDIA_PROJECTION
BIND_ACCESSIBILITY_SERVICE
MyAccessibilityService
ScreenCaptureService
com.grofers.customerapp
com.zeptoconsumerapp
com.zepto.customer
```

The active app may request microphone and coarse/fine location just in time.
It must not request screen capture, overlay or AccessibilityService.

## Physical-phone acceptance suite

All live tests stop after a verified cart unless a separate approval-reviewed
release explicitly authorises checkout testing. Never open checkout, place an
order or make a payment in this change.

1. Fresh install: confirm the first screen asks only for Swiggy connection and
   optional analytics consent; no Android permission is requested on launch.
2. Returning user: confirm the voice/text composer is above the fold and the
   connected status is announced correctly at large font scale.
3. Voice/text continuity: type a request, use voice for the next request, then
   edit with text; confirm state and draft content remain coherent.
4. Microphone denial: deny once and permanently; confirm typed input remains
   fully usable and Settings recovery is clear.
5. Address ranking: verify the most recently used address is preferred; grant
   optional location and confirm only a nearby saved address is suggested.
6. Address confirmation: verify the selected saved label and shortened street
   or apartment address are shown and spoken before discovery.
7. Recent orders: replay every recent Instamart order as a read-only discovery
   plan, including the longest order, and compare found/unavailable/ambiguous
   counts without printing item names or address data to logs.
8. Complicated products: cover pack size, quantity, duplicate wording,
   ambiguous brands, unavailable items, substitutes and plural quantities.
9. Review/cancel: generate a long cart plan, inspect all rows, cancel and prove
   the server cart did not change.
10. Controlled mutation: after the plan is verified, apply one small confirmed
    cart plan, read the cart back and remove only the test-added items. If the
    cart update cannot be verified after the follow-up wait, stop and inspect
    Swiggy instead of retrying. Stop if the pre-existing cart cannot be
    distinguished safely. Do not continue to checkout.
11. Session expiry: force or observe a 401 and confirm the app requests Swiggy
    reconnection instead of silently falling back to screen automation.
12. Feedback: check manual feedback, verified cart, confirmed order and D1/D5.
    Mock both a placed and a non-submitted order; never buy to trigger feedback.
    Check one prompt after acknowledging the placed attempt, none on an uncertain
    order, and that Not now, a cancelled edit and reselection send no correction.
    In the opt-in private tester path only, send a synthetic example and verify
    its receipt separately from Analytics; no real list or logs in analytics.
13. Analytics: with consent off, confirm no Analytics/Crashlytics upload. With
    consent on, confirm only coarse install-level timing, completion and
    reliability signals are recorded, with no grocery, product, address, cart,
    GPS or identity text. If Google Ads conversion measurement is enabled in
    the account, only these same coarse events should be linkable; no shopping
    payload should be present.

## Checkout acceptance checklist

Checkout is an enabled and authorized product feature. The live transaction
cases below still require separate explicit test authorization; the current
phone acceptance gate stops after cart verification, before
checkout/payment/order.

### Offline checks

1. With the checkout flag off, verify the app still launches into the existing
   cart-only experience and exposes no new checkout entry point.
2. Confirm the checkout flag stays off across app restart, process death and
   background/foreground transitions.
3. Exercise the checkout state machine with mocked data only and confirm it
   cannot write or surface any payment credential, PIN, card or VPA data.
4. Confirm no new Android permissions are requested for checkout.
5. Confirm totals, address labels and payment-method labels render correctly at
   large font scale and do not clip or overlap.
6. Confirm timeout handling does not trigger an automatic retry loop.
7. Confirm a double tap does not duplicate a pending checkout or mutate the
   cart twice.
8. Confirm partial local storage loss falls back to a safe disabled state and
   does not resurrect stale checkout details.
9. Confirm unmatched address, GPS-off and empty-location cases keep checkout
   disabled or force an explicit user re-review.
10. Confirm no grocery, order or payment-ID analytics are emitted from checkout
    plumbing.

### Live tests, approval required

1. Open the approved checkout build and review the full cart, saved address,
   fees, total and payment-method summary before any external payment handoff.
2. Confirm UPI handoff uses the trusted payment-provider bridge into the UPI
   app and never collects or stores PIN, card or VPA data in Beta.
3. Confirm cash on delivery is surfaced only when Swiggy returns it.
4. Confirm the encrypted backend recovery record retains the reviewed cart,
   address and provider receipt only while unresolved, then removes them when
   resolved. Verify the reduced terminal record and no shopping analytics.
5. Confirm backgrounding the app, killing the process, or returning later
   resumes from the persisted recovery state without automatic retry.
6. Confirm a timeout or readback failure stops safely and asks for review
   instead of retrying checkout automatically.
7. Confirm accessibility, large font and delayed-input flows still present the
   same totals and payment-method review before any external handoff.
8. Approval must cover the specific basket and spending limit before any live
   checkout: even opening a UPI bridge may create a pending order, and COD can
   place an order immediately. Do not approve a payment or complete a purchase
   unless that specific action has also been approved by the user.

Use Espresso for Beta UI, UI Automator only for Android/Swiggy UI that cannot be
controlled in-app, and ADB for installation and logs. Never include user-private
order contents, addresses, tokens or authentication codes in committed output.

## Enhanced list understanding privacy and release checks

This optional feature is off by default and requires affirmative in-app
consent. Verify the consent choice persists correctly and that disabled or
failed consent blocks provider requests. With the feature enabled, confirm
the exact provider/contract payload is sent through Beta's backend and returned
as a review-only structured draft. The planned public OpenAI interpreted
contract includes the unchanged typed/transcribed instruction and only
bounded matching-listing details described by its disclosure. Confirm saved
addresses, GPS, recent-order history and OAuth/connection tokens are not
automatically added. Test adversarially with personal data in the instruction:
explain that users may include such data and it may reach the provider. Confirm
provider keys are backend-only (not in the APK) and operational logs contain
provider, token counts and latency only, never instruction text. Make no
unverified provider retention or deletion claims. Review all provider
disclosures and the Data Safety mapping before a release; do not assume a legal
classification from this checklist.
Verify that the encrypted local shopping draft persists with AI off without
causing a provider call, and that choosing **Off — standard matching** in
Settings blocks future provider calls. Verify that a draft last saved more than
24 hours ago is not restored, while recognizing that load-time expiry does not
physically delete the encrypted record; it may remain until overwritten or app
data is removed.

Measure structured-draft quality against a documented genuinely NEW unseen evaluation set and
record the result. The current release gate is at least 95/100 usable whole
baskets and 19/20 usable long baskets, with no known silent quantity or dietary
errors. This is a measured release criterion, not a user-facing guarantee. The
older v8 results are historical evidence only, not current qualification; the
latest provider comparison records exposed DEV at 9/20 whole and immutable NEW
at 16/100 overall and 0/20 long. DEV is not qualification, and the immutable NEW
result fails the gate
([comparison](docs/INTENT_PROVIDER_DEV_COMPARISON_2026-10-22.md)). Keep the
feature off by default and allowlisted to owner-approved connections; do not
enable a broad connected rollout. Keep purchase/order tests mocked; no
purchases were tested for this documentation change.

### Conditional public OpenAI candidate — not live

The Nov 7 consent design and local capability do not update the current
OFF/Gemini release, live listing, or public privacy page. Do not describe
OpenAI as live or available. Before any candidate opts in, verify both the
named build (`BETA_INTENT_INTERPRETED_ENABLED=true` and
`BETA_INTENT_PUBLIC_OPENAI_ENABLED=true`) and default/off build; the public
flag without the interpreted contract must fail early. Test named OpenAI
consent separately from explicit per-request **Standard matching**. Consent
cancel, failed save, and revocation before dispatch must block sending; force a
late callback after revocation and confirm it cannot restore or apply results.
Use the ordinary hosted backend for one controlled unchanged basket and prove
no cart mutation. Confirm exact unredacted user text and bounded, truthful
matching-listing details, and make no provider retention, deletion, training
or recall claims. Re-measure complete baskets independently against the unseen
set gates; keep provider reachability/catalogue availability distinct from
model review and general quality. Separately verify Play review/approval and
actual tester availability before claiming either.

## Fulfillment-request quote retention checks

Use offline or mocked cart flows. Verify fulfillment-request quotes are saved
in encrypted no-backup device storage before cart changes and are shown and
read aloud at cart review and final checkout. Both confirmations must require
acknowledgment that Beta does not schedule delivery, choose another store or
guarantee fulfillment. Confirm quotes append/deduplicate, do not expire
automatically, survive process death and failed/cancelled/partial attempts,
and clear only for the exact note snapshot reviewed and submitted by this
device after its matching attempt is confirmed placed and Done. Verify
restart/cross-device recovery or changed notes may retain them for later
review; clearing app data or uninstalling removes local notes. Confirm disconnecting Swiggy does
not clear them, they are not backed up to the backend, and quote text never
appears in analytics or logs. Recheck the actual shipped payload and Data
Safety mapping before release; this preparation document does not edit or
submit a Data Safety form.

Also simulate a corrupted/unreadable saved request. Verify Beta warns that it
cannot read the old request (which may concern timing or the shop) and cannot
arrange those details. Require checkbox acknowledgment and a separate explicit
Forget unreadable request action. Discard only if the record remains
unreadable, verify the encrypted empty tombstone, then return to the list/cart
for fresh review. Confirm this path does not mutate the cart, place an order or
retry automatically; readable quotes must not gain a general discard action.

## Store assets

- Keep `play_store_assets/app_icon_512.png`.
- Use the Swiggy-only `play_store_assets/feature_graphic_1024x500.png`.
- Capture new phone and tablet screenshots from the final verified build.
- Delete old Play image sets through the Publisher API before uploading the new
  sets so legacy provider/permission screens cannot remain visible.
- Do not upload the retired AccessibilityService or media-projection review
  videos; those belong only in the private archive.

## Play readback and release

- Package: `live.betaapp.android`
- Open-testing API track: `beta`
- Historical pre-upload note, superseded by the 4 October upload: version 21
  was the intended candidate. Re-read every track and uploaded bundle before a
  future submission; this old note is not current Play status.
- Upload the signed AAB, assign it to `beta`, commit the edit, then read the
  track and localized listing back through the API.
- A Play edit commit proves submission, not review approval or availability.

For a future reviewed candidate only (not run during this documentation
update), publisher syntax requires an explicit release name (max 50
characters) and reviewed plain-UTF-8 notes file (max 500 characters):

```powershell
py scripts/publish_play_release.py publish `
  --credentials "<service-account.json>" `
  --aab "<signed-candidate.aab>" `
  --verified-aab-sha256 "<64-hex-SHA256-from-qualification>" `
  --version-code "<new-version-code>" `
  --listing-dir "<reviewed-listings>" `
  --screenshots-dir "<verified-final-build-screenshots>" `
  --release-name "<reviewed-release-name>" `
  --release-notes-file "<reviewed-UTF8-notes.txt>"
```

Even for a draft, use the SHA-256 recorded independently during qualification
of the exact signed AAB. Do not hash the current output at upload time to set
the pin. Any rebuild or byte change requires requalification. A matching hash
does not prove build flags, test results or availability to Play testers.

While version 16 is still distributed anywhere, the Data Safety form and
privacy policy must cover the union of its legacy screen-assisted behavior and
version 17's direct Swiggy/analytics behavior. Narrow the declarations only
after fresh Play readback proves no legacy bundle is active on any track.
