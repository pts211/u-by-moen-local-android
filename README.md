# Setup app for U by Moen Local (Android)

Unofficial. Not affiliated with, authorized by or endorsed by Moen.
"Moen" and "U by Moen" are trademarks of their owner.

A small Android app that gives a U by Moen smart shower controller
your Wi-Fi details during setup, in place of the Moen app. It is one
step of [Local Control for U by Moen](https://github.com/pts211/ha-u-by-moen-local),
which moves a shower from Moen's cloud to your own Home Assistant.

**Early release.** It has had little testing beyond one household.

On the phone the app is called **U by Moen Local**.

## What it does

1. Home Assistant's converter app shows a setup link. Opening it on
   the phone starts this app.
2. You pick your home Wi-Fi network and type its password, then the
   PIN on the controller's screen.
3. The phone joins the controller's own temporary network for a
   moment, hands over the details, and returns to your Wi-Fi.

The Wi-Fi password and the PIN go from the phone to the controller
only. They are not sent to Home Assistant or anywhere else, and the
app keeps nothing after it closes. It has no analytics and contacts no
server of this project.

It can also be started by itself, for a controller already on local
firmware that is being moved to another Wi-Fi network.

## Install

Download the APK from [Releases](../../releases) and open it on the
phone. Android will ask you to allow installing from that source.
Needs Android 10 or later.

**Check it first.** Every release is signed with the same key. Its
certificate's SHA-256 fingerprint is:

```
B8:70:AA:49:E9:C2:9D:82:98:58:BA:51:5C:C9:C7:42:BC:F6:D0:54:5B:81:0F:DF:35:6B:83:0E:19:34:96:78
```

With the Android SDK's build tools you can confirm a download:

```
apksigner verify --print-certs u-by-moen-local-setup-<version>.apk
```

Each release also lists the SHA-256 of the APK file.

The app is not on Google Play and its developer is not registered with
Google. Android will say so. From 2027 Google plans to require an
extra one-time step on the phone before apps like this can be
installed.

## Permissions

| Permission | Why |
|---|---|
| Wi-Fi state and change, network state and change | To join the controller's setup network and return. |
| Location | Android gives the list of nearby Wi-Fi networks only to apps allowed to use location. It is used for that list alone. If you refuse, type the network name by hand. |
| Internet | To talk to the controller on its own network, over plain HTTP, which is all the controller's setup server speaks. |

## Build it yourself

Plain Java, no Gradle. Needs a JDK 17 or later and an Android SDK with
`platforms;android-35` and `build-tools;35.0.1`.

```sh
ANDROID_SDK_ROOT=/path/to/sdk JAVA_HOME=/path/to/jdk bash build.sh out
```

That makes an APK signed with a throwaway debug key. It will not
install over a released version, which is signed with the release key.

## Reporting problems

Please open an issue. Pull requests cannot be merged here: the files in
this repository are published from another source.

## Licence

This project's own code, documentation and firmware patches are
licensed under the [GNU General Public License, version 3](LICENSE)
(`GPL-3.0-only`). Copyright the U by Moen Local contributors.

The licence does not cover Moen's firmware. That is Moen's work, and
it is offered unmodified as a separate file. "Moen" and "U by Moen"
are trademarks of their owner.
