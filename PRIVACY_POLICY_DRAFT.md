# Beta Privacy Policy

**Last updated: December 25, 2026**

Beta helps you build and review Swiggy Instamart carts by voice or text.
It helps you find products, review proposed cart changes and add only the
items you confirm. In the enabled checkout build, Beta also shows the full
cart, delivery address, fees, total and payment method before you hand off to
payment.

## Information Beta processes

- Grocery requests you type or dictate.
- A pseudonymous Beta installation identifier used to maintain your connection,
  verify cart updates and protect one-time confirmations.
- An encrypted Swiggy connection token, saved address details, recent Instamart
  purchase history, address-specific product results and availability, proposed
  selections, current cart contents and the saved address you confirm.
- Basic app and device information needed for security, reliability and support.
- Feedback text and diagnostic logs only when you choose to submit them.

Beta saves the shopping list you type or dictate as an encrypted draft on your
device, excluded from Android backup, including when Enhanced list understanding
is off. During list correction, the draft can also retain your original wording, the current wording and an unfinished edit so you can resume it. Beta will not restore a draft more than 24 hours after its last save.
Expiry is checked when the draft is loaded; the encrypted record may remain
until overwritten or Beta app data is removed. Fulfillment-request quotes have
separate retention rules described in the checkout section below.

Beta does not receive your Swiggy OTP, PIN, card number or VPA. It does not
store raw voice audio. The enabled checkout build requires separate
confirmation before the order is placed.

## Checkout and payment

When checkout is enabled, Beta presents the full cart, saved address, fees,
total and payment method before any payment handoff. UPI approval happens in
your UPI app. Beta never asks for your PIN, card number or VPA. If Swiggy
returns cash on delivery, Beta can surface that option too.

For recovery only, Beta keeps an encrypted backend record containing the
confirmed cart, delivery address, selected payment method, provider receipt
and transaction identifiers while an order attempt is unresolved. Resolved
records are reduced to the attempt ID, order IDs, status and recovery
timestamps; the basket, address and payment link are removed. Unresolved
records do not expire automatically, because forgetting them could allow a
duplicate order. In encrypted no-backup storage, the app also saves
fulfillment-request quotes locally before cart changes are applied. They are
shown and read aloud at cart review and final checkout. At both confirmations,
you must acknowledge that Beta does not schedule delivery, choose another
store, or guarantee those fulfillment details. Quotes append and are
deduplicated, do not expire automatically, survive process death, and remain
after failed, cancelled or partial attempts. The exact note snapshot reviewed
and submitted by this device is cleared only after its matching attempt is
confirmed placed and you tap Done. If recovery follows a restart or an attempt
from another device, or notes have changed or become unreadable, notes may be
retained for later review rather than automatically cleared. You can also
clear Beta's app data or uninstall. If a saved request becomes unreadable, Beta warns that it
cannot read the old request, which may concern timing or the shop, and cannot
arrange those details. After a separate acknowledgment and explicit choice to
forget it, Beta discards it only if it is still unreadable, verifies an
encrypted empty-state marker, and returns to the list/cart for fresh review;
this does not mutate the cart, place an order or retry automatically. Readable
quotes do not have a general discard action. They are not backed up to Beta's
backend. Quote text is not included in analytics or diagnostic logs; optional
AI handling of your typed or transcribed instruction is described below.
Grocery, order and payment IDs are not used for analytics. No new Android
permissions are required for this flow.

## Voice and location

When you tap the microphone, Android's speech-recognition provider may process
your voice and return text to Beta. Beta does not upload or store raw voice
audio.

Location permission is optional. If granted, your phone reverse-geocodes the
current device location and uses the result only to rank nearby saved Swiggy
addresses. Beta does not send raw GPS coordinates to its backend or analytics.
Android's location and geocoding providers may process the location to return
the nearby area. You always choose and confirm the delivery address.

## Optional Enhanced list understanding

On enrolled Open Testing phones, Beta offers AI shopping on first use.
AI shopping currently uses DeepSeek. Earlier versions may offer Gemini,
DeepSeek or OpenAI. Only with permission does the named service receive
the typed or transcribed shopping list and, for AI suggestions, relevant
Swiggy listing titles, brands, pack sizes and temporary option numbers.
Leave personal details out of the list. The AI service cannot change a cart,
pay or order. From 0.3.7, review the suggested changes together and tap Add
to update the cart. Ordering requires separate confirmation of the entire cart,
address, total and payment method. Earlier AI previews cannot update the cart.
Choose Shop without AI under Settings → Help finding items for
standard shopping without sharing the list with an AI service.
Beta records a random attempt reference, timings, stages, response status and
aggregate outcome counts. A separate tester code derived from the installation
can be shared with the developer for enrollment; it is not sent to the provider.

Saved addresses, GPS/location, recent-order history, Swiggy OAuth/connection
tokens and other account data are not automatically included in this AI
request. Beta's backend may record coarse operational metadata for this
feature, such as provider, token counts and latency; it does not log grocery
instruction text. Provider handling, retention and use of submitted content
depend on the selected provider's current terms and policies. Beta does not
promise zero retention or non-use for model training across all providers.
Review the providers' official information: [Gemini API terms](https://ai.google.dev/gemini-api/terms),
[DeepSeek Privacy Policy](https://platform.deepseek.com/downloads/DeepSeek%20Privacy%20Policy.pdf)
and [OpenAI data-use policy](https://openai.com/policies/how-your-data-is-used-to-improve-model-performance/).
Provider API keys are kept on the backend and are not included in the Android
app package.

## Optional analytics and crash reporting

Google Analytics for Firebase and Firebase Crashlytics are off by default. If
you opt in, Beta records pseudonymous usage timing and reliability signals so
we can understand whether people can connect, verify a cart, complete feedback
and return to the app. Those same coarse events may also be linked to Google
Ads conversion measurement when the Play/Google account setup is enabled.
Firebase may process an app-instance identifier, device/app information and an
approximate location derived from the network connection.

These signals are used to improve Beta, diagnose reliability and measure
campaign performance at a coarse level only. They are limited to counts,
timing, completion states and verified-cart / return events; grocery requests,
product names, cart contents, saved addresses, Swiggy order details, feedback
text, raw GPS and other shopping payloads are never sent to Firebase Analytics
or Google Ads. Android Advertising ID collection and personalised ads are
disabled. You can change analytics consent at any time in Beta Settings.

Consented correction counts distinguish a saved list or phrase edit, a changed
product selection, and a removed preview row. They do not contain either version
of the list or identify the products. Giving feedback is optional and separate
from analytics. In an explicitly enabled private tester preview, you can review,
edit and send a specific example directly to Beta support. It is never included
in Firebase Analytics or Google Ads, and no example is sent by opening the form.

In builds offering basket changes, typing or dictating a change does not
update your Swiggy cart. Showing a proposed change sends the instruction to
Beta to prepare another review. Optional wrong-item reports and ratings go
to Beta, not the shop. A cart is not counted as a completed order. If you do
not report or rate, you can still shop.

An enrolled tester can separately turn on **Share my grocery corrections
(7 days)**. While enabled, Beta can link the first suggested basket, the
proposed and accepted changes, the selected products and quantities, and any
wrong-item reports or ratings to the same test basket. Supported shopping
wording may be retained; other wording may be omitted. Use shopping words
only. Do not enter contact details, addresses, authentication codes or payment
information. This optional journal does not include audio, raw location,
payment credentials or your past orders. Private details are encrypted and
access is restricted. Sharing is off by default; turning it off stops new
private collection. Diagnostic records have a seven-day expiry. These
shopping details are not sent to Firebase Analytics, Crashlytics or Google Ads.

## Why information is used

- To keep your Swiggy connection working securely.
- To show and rank saved addresses while keeping the final choice with you.
- To search the live catalogue for the confirmed address and rank relevant
  available products using recent choices.
- To show an exact cart plan, make only the changes you confirm and verify the
  resulting cart after a short delay.
- To provide support, investigate failures and improve reliability.
- If you opt in, to understand app reliability and return visits.
- If you separately enable and use Enhanced list understanding, to create a
  review-only structured draft from your shopping instruction.
- To retain fulfillment-request quotes locally for review at cart review and
  final checkout; this does not schedule delivery or select a different store.

## Sharing and storage

Beta sends the information needed for the cart and checkout flow to its backend
on Google Cloud and to Swiggy's authorised MCP service. Swiggy connection
tokens are encrypted at rest. In no-backup storage, Beta keeps an opaque
attempt marker when checkout is waiting for external completion and encrypted
local copies of fulfillment-request quotes. These quote copies are retained
and cleared as described above; they are not backend backups. Google processes opted-in
analytics and crash data as a service provider, and the data is limited to
coarse timing, counts, reliability states and, when enabled, coarse Google Ads
conversion measurement. Beta does not sell personal data.

## Older test versions

Versions distributed before 0.3.0 may have offered Blinkit and a
screen-assisted mode. During a user-started flow, those older versions could
use Android screen capture and AccessibilityService to process visible grocery
app text, product information, cart contents, buttons and visible delivery
details. The 0.3.0 Swiggy-only app does not request screen capture, overlay or
AccessibilityService access. This section will remain while an older test
bundle is still distributed through any Google Play track.

## Your choices and deletion

- You decide when a cart flow starts and can cancel before any cart update.
- You choose and confirm the address and the proposed cart changes.
- Voice, location, analytics, feedback and diagnostic-log sharing are optional.
- You can disconnect Swiggy or turn analytics off in Settings.
- You can turn AI shopping off in Settings → Help finding items by selecting
  **Shop without AI** (Standard matching in older builds). Turning it off does not
  delete your saved draft or recall instructions already sent to a provider.
- Readable local fulfillment-request quotes remain through failed, cancelled
  and partial attempts. Only the exact note snapshot reviewed and submitted by
  this device clears after its matching attempt is confirmed placed and Done;
  restart/cross-device recovery or changed notes may retain them. App-data
  removal/uninstall also clears them. An unreadable quote can be
  discarded only through the explicit acknowledged recovery action described
  above; there is no general discard action for readable quotes.
- To request deletion, email `gandharv@musicaigeneration.com` with the subject
  `Delete my Beta data`. Include any tester email address you used and say the
  request is for Beta. We review and action deletion requests within 14 days.

Deletion covers Beta connection tokens, saved shopping/recovery data and
support records that can be associated with your request. Disconnecting Beta
does not delete your Swiggy account or Swiggy orders. If an order or payment is
unresolved, its recovery record must first be reconciled to avoid a duplicate
purchase. Disconnecting Swiggy does not delete locally retained quotes; clear
app data or uninstall Beta to remove them. Minimal hashed attempt fences are retained for duplicate-order
prevention; they contain no basket, address or payment credentials. We explain
any necessary retention when responding to a deletion request.

Questions and deletion requests: `gandharv@musicaigeneration.com`.
