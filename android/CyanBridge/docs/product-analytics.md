# Product Analytics

CyanBridge sends minimal first-party product analytics to the CyanBridge website so usage and product hypotheses can be measured without requiring an email address for normal app use.

## Installation identity

`InstallationIdentity` reuses the existing random UUID stored under `pro_feature_feedback / installation_id`. It is not the Pro API token, Android ID, advertising ID, IMEI, serial number, or email address.

The server HMACs the UUID before storing it in the analytics namespace.

## Daily activity heartbeat

`AnalyticsClient.recordDailyHeartbeat()` is invoked from Android activity lifecycle callbacks registered by `MyApplication`. This deliberately counts foreground activity rather than background services.

Nothing is sent before the "What brought you to CyanBridge?" window (`AcquisitionReasonScreen`, both apps, once after setup) is answered. Its "Share anonymous app analytics" switch starts on, and either button saves it. While it is on, an installation sends at most one successful heartbeat per UTC day.

Payload fields:

- random installation UUID
- CyanBridge app version
- platform (`android`)
- distribution (`google_play` or `direct`)

If a CyanBridge Pro relay token already exists, it is sent only in the HTTP Authorization header so the website can associate the installation with the existing relay account. The token is not used as the analytics identifier.

## Setup and feature counts (Android and iPhone)

`UsageRecorder` (shared/analytics) counts which setup screens were shown and which features were started, worked, failed or were stopped, so failures in the field can be found and fixed. `UsageAnalytics.recorder` is the app's instance: `AndroidUsageAnalytics` and `IosProductAnalytics.installUsage` create it. It is not installed on Firebase Test Lab devices.

- The features are the `UsageFeature` list. A step says which setup screen, glasses family or kind of answer; a reason is a short token such as `no_photo`, `not_heard` or `timeout`. `SyncCensus.token` cuts both to `[a-z0-9_]`, 40 characters.
- One attempt has one result. A question also carries whether the screen was off when it started. iPhone apps cannot see the screen, so there it means that the app was not in front.
- Pairing fails after 90 seconds without a connection (Meta glasses: 5 minutes without a registration, which happens in the Meta AI app). Audio glasses and, on iPhone, MYVU glasses are only selected, so no pairing is counted for them.
- Android also counts that the app crashed since the last start (not where).
- The same switch covers these counts. Until the window is answered they stay on the phone; saving it with the switch off deletes them and nothing is counted afterwards. An answer given in an earlier version keeps its value and nobody is asked again. So people who leave during setup and never come back are not in the numbers.
- Uploads go to `POST https://cyanbridgelabs.com/api/analytics/usage` 30 seconds after a count, when the app is left, and when it is opened, without the Pro token. What cannot be sent waits (at most 300 different counts).
- The answer to the first setup question (whether someone uses the app because of low vision) must never be counted, only that the question was shown.

The website stores them apart from the heartbeat, under a different hash: `docs/APP_USAGE.md` in the website repository. Deploy the website before an app that sends a new feature name.

## Data not included

The product analytics client does not send:

- photos or video
- microphone audio or recordings
- prompts or AI responses
- transcripts
- contacts
- local files
- local-model input/output
- smart-glasses media contents
- the answer to the setup question about low vision

## Acquisition hypothesis survey

The window (Android and iPhone) asks for one primary reason and up to two optional secondary reasons:

- local/offline AI
- model/provider choice
- privacy/data control
- open-source transparency
- accessibility/visual assistance
- smart-glasses compatibility
- curiosity/experimentation
- other

The question can be skipped. A submitted survey is queued locally first, so a temporary network outage does not lose the response. Pending responses are retried on a later foreground session.

The accessibility option is intentionally phrased as a product use case; it does not ask the user to disclose a medical diagnosis or disability status.

## Endpoint contract

Production endpoints are hosted at `https://cyanbridge.vercel.app`:

- `POST /api/analytics/heartbeat`
- `POST /api/analytics/acquisition`

Analytics intentionally use the canonical CyanBridge service URL instead of the user-configurable AI relay URL. Custom/local AI routing therefore does not redirect product-analytics requests to a third party.
