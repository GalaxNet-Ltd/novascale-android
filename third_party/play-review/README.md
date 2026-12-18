# Google Play In-App Review

Only the Play variant links Google's review SDK. Its two AARs declare the
[Play Core SDK Terms of Service](https://developer.android.com/guide/playcore/license)
and contain `LICENSE`, `third_party_licenses.json` and `third_party_licenses.txt`.
The [Google APIs Terms of Service](https://developers.google.com/terms) also
apply. NovaScale's Apache-2.0 license covers its own adapter. The build obtains
the Google libraries from Google Maven and uses the Play services Tasks and
Basement dependencies already resolved for Billing.

For each Play variant, Gradle extracts all three files directly from each
resolved AAR under `assets/legal/play-review/review/` and
`assets/legal/play-review/core-common/`. Settings → About & legal →
Third-party notices displays each module's text once. In these versions
the two text files within each module are identical. The Community variant
omits these generated assets.

| Google Maven artifact | SHA-256 |
| --- | --- |
| [review 2.0.2 POM](https://dl.google.com/dl/android/maven2/com/google/android/play/review/2.0.2/review-2.0.2.pom) | `df4f2490cddb651ffbe784c8c5b979ec69996bc687ca7cd678c7d5f65b2897e8` |
| [review 2.0.2 AAR](https://dl.google.com/dl/android/maven2/com/google/android/play/review/2.0.2/review-2.0.2.aar) | `1602026678231dba0f7482d1244e45ff83d9ff22fc8b6d6be8961228ac7a32dd` |
| [core-common 2.0.4 POM](https://dl.google.com/dl/android/maven2/com/google/android/play/core-common/2.0.4/core-common-2.0.4.pom) | `8dde961cb7e10ca5fa0e55261e7babc1e340bf5972ba3538c7cf4e34d338efbe` |
| [core-common 2.0.4 AAR](https://dl.google.com/dl/android/maven2/com/google/android/play/core-common/2.0.4/core-common-2.0.4.aar) | `36400824014fc61d9379b13dd1ab13f6514847fb04347c0fdfe618bace78f3ed` |

Google Play handles [review text and ratings](https://developer.android.com/guide/playcore/in-app-review#data-safety).
The app receives no rating or submission status.
