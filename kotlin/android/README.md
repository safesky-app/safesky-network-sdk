# SafeSky Network API for Android

The Android layer of the Kotlin client, `app.safesky:safesky-network-android`. It depends on the core (`safesky-network-kotlin`, in the folder above) and on nothing else but the Android framework, from Android 7 (API level 24).

```kotlin
val client = Client("ssn_live_...")
val network = AndroidNetwork.attach(applicationContext, client)
// ... the flight ...
network.close()
client.close()
```

* `AndroidNetwork` forwards the system's default network callback to the client as the platform signal, with the identity of the network, so a repeat is ignored and a lost network is not a signal.
* `CellularAwareTransport` keeps the UDP socket on the default route while it reaches the internet, and binds it to the cellular network when it does not (the Wi-Fi of a traffic receiver), resolving the host through that network; a cellular network that went away is a dead socket, replaced at once by the client.
* The manifest declares `INTERNET`, `ACCESS_NETWORK_STATE` and `CHANGE_NETWORK_STATE`.

The documentation, including what stays yours (a foreground service of type `location` in flight, the sends, the badge for the pilot), is the Android section of `../README.md`, which is also the Kotlin page of the SafeSky Network Developer Portal.

## Build and tests

```
export ANDROID_HOME=~/Library/Android/sdk   # or wherever the Android SDK is
gradle :android:test                        # the Android scenarios A1 to A4, on the JVM
gradle :android:assembleRelease             # android/build/outputs/aar/
gradle publishToMavenLocal                  # the core and the Android library, same version
gradle :android:connectedDebugAndroidTest   # the device check D1 to D5, on a phone or an emulator attached with adb
```

Without the Android SDK the module is left out of the build, and the core builds alone. The device check (`src/androidTest`) is the only place the real `ConnectivityManager` runs: do it on a phone with a SIM, once on a normal network and once joined to a Wi-Fi without internet (a hotspot whose phone has mobile data off), and read the logcat tag `SafeSkyDeviceCheck`, before a release that changes the Android library.

## Licence

Apache License 2.0, copyright SafeSky SRL (`LICENSE` and `NOTICE` in the folder above). Connecting to the SafeSky Network with it is governed by the SafeSky Network Terms.
