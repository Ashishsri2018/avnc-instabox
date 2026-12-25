
<p align="center"><img src="metadata/en-US/branding/wordmark.svg" alt="AVNC Banner" height="200"></img></a>


<p align="center"> <b>AVNC</b> is a VNC client for Android. </p>

<p align="center"> <b>AVNC Instabox</b> adds native cloud VM provisioning for Instabox-compatible and Freestyle APIs. </p>

-------------------------------------------------------------------------------

## AVNC Instabox

This fork installs alongside original AVNC using the application ID
`com.gaurav.avnc.instabox` (application label **AVNC Instabox**). It keeps
AVNC's existing saved profiles, viewer, and native VNC client, and adds cloud
SSH-VNC connection providers.

### Download

APKs are published on the
[GitHub Releases page](https://github.com/Ashishsri2018/avnc-instabox/releases).

### How it works

1. Open **AVNC → Cloud / SSH connections → Add connection** and choose a
   provider connector.
2. Provider credentials are stored locally with Android Keystore-backed
   encrypted preferences. They are never added to normal AVNC Room profiles,
   exports, or QR codes.
3. A foreground service keeps provider setup and the native SSH tunnel alive.
4. Before connecting, the app resolves the machine, starts or resumes it when
   needed, prepares the desktop, and obtains a short-lived SSH token over HTTPS.
5. The token is used as the exact SSH `none` authentication login through
   `sshlib`. No Termux, external SSH binary, shell, or `sudo` is used.
6. The app opens a local port-forwarded SSH tunnel and connects the existing
   native libvncclient engine to the VNC target inside the machine.
7. Temporary provider identities/tokens are cached only when safe and revoked
   on disconnect where supported. Viewer preferences such as touchpad gesture
   style, view mode, zoom, and zoom lock are remembered per provider connection.
8. Advanced settings expose the VNC desktop size (Instabox: 800-2560 × 600-1600),
   image quality (0-9), raw-encoding mode, optional VNC password, and SSH
   host-key pin. Provider API traffic reuses HTTP keep-alive connections and
   polling respects long-poll operation updates and retryable `Retry-After`
   responses.

Optional SSH host-key SHA-256 pinning is supported. If left empty, the host
key returned by the provider token is used when available; otherwise AVNC's
normal host-key confirmation flow applies.

### Supported providers

#### Instabox-compatible API

The app talks to the Instabox REST API using `X-API-Key` authentication:

- `GET /v1/machines` — discover machines; the editor can also auto-fetch the
  machine ID when the field is left empty on Save/Connect.
- `GET /v1/machines/{id}` — check machine state.
- `POST /v1/machines/{id}/start` or `/resume` — bring a stopped/suspended
  machine to `running`.
- `GET /v1/operations/{id}?wait=25s` — wait for start/resume operations.
- `POST /v1/machines/{id}/desktop` — check status, install the desktop if
  needed, and start it at the configured resolution.
- `POST /v1/machines/{id}/ssh-tokens` — create/cache an ordinary expiring SSH
  token. The token is used directly with native SSH none-auth.

The API base URL must be HTTPS, except for local development endpoints on
`localhost`/`127.0.0.1`.

#### Freestyle API v5

Freestyle support uses the dedicated `Authorization: Bearer <api-key>` API:

- `GET /v5/vms/{slug-or-id}` — resolve the VM and read its state.
- `POST /v5/vms/{id}/start` — start a non-running VM.
- `POST /v5/identities` — create a temporary identity.
- `POST /v5/identities/{id}/permissions/vm` — grant the identity access to the
  resolved VM ID.
- `POST /v5/identities/{id}/tokens` — request a 15-minute token.
- `DELETE /v5/identities/{id}` — best-effort identity revocation on disconnect
  or token refresh.

The SSH login is constructed as `vmId+username:token` using the resolved VM
ID, not the user-entered slug. Freestyle does not provision the desktop; the VM
must already have a VNC server running at the configured VNC host/port. The VM
itself is never deleted by AVNC.

#### Manual/custom SSH-VNC

Manual mode makes no provider API calls. It accepts a custom SSH gateway host
and port, token/password/private-key authentication, VNC target host/port, and
optional VNC password. This is useful for any machine that is already reachable
by SSH and already runs a VNC server.

### Known limitations

- Disconnecting AVNC does **not** stop the remote machine. The Pause action uses
  Instabox `/suspend` or Freestyle `/pause`; it keeps memory/processes and
  stops compute billing for the paused time (storage still counts). There is no
  Stop button in the app yet. An Instabox paused machine cannot be stopped
  directly without resuming it or discarding memory; a Freestyle stopped VM is
  powered off from inside the guest.
- Paused/stopped machines are started or resumed automatically when connecting.
- Freestyle does not provision a desktop: the VM must already have a VNC server
  listening at the configured VNC host/port. Instabox desktop provisioning
  accepts sizes in the documented range 800–2560 × 600–1600; smaller VNC
  resolutions are possible only with a VNC server configured inside the VM
  (Freestyle or Manual mode).
- Provider connections are stored in encrypted provider storage and listed under
  **Cloud / SSH connections**, not in normal AVNC Room profiles/exports.
- Release APKs are currently signed with the Android debug certificate for
  sideloading, not with a Play Store/release keystore.

### Release signing

Release builds are signed with the existing certificate when all four
environment variables are set: `AVNC_KEYSTORE_PATH`,
`AVNC_KEYSTORE_PASSWORD`, `AVNC_KEY_ALIAS`, and `AVNC_KEY_PASSWORD`. Keep the
keystore and passwords outside the repository.

-------------------------------------------------------------------------------


### Features
- Material Design (with Dark theme)
- Configurable gestures
- Virtual Keys
- VNC Repeater support
- Wake-on-LAN support
- Built-in SSH tunnel (VNC over SSH)
- Picture-in-Picture mode
- View-only mode
- No-video mode
- Automatic Server Discovery (Zeroconf)
- Import/Export servers
- Clipboard Sync with server
- `vnc://` URI support
- TLS support (AnonTLS, VeNCrypt)
- Tight encoding support


[<img src="https://fdroid.gitlab.io/artwork/badge/get-it-on.png" alt="Get it on F-Droid" height="80">](https://f-droid.org/packages/com.gaurav.avnc/)
[<img src="https://play.google.com/intl/en_us/badges/static/images/badges/en_badge_web_generic.png" alt="Get it on Play Store" height="80">](https://play.google.com/store/apps/details?id=com.gaurav.avnc)

### Screenshots

[<img src="metadata/en-US/images/phoneScreenshots/1.jpg" width="250">](metadata/en-US/images/phoneScreenshots/1.jpg)
[<img src="metadata/en-US/images/phoneScreenshots/2.jpg" width="250">](metadata/en-US/images/phoneScreenshots/2.jpg)
[<img src="metadata/en-US/images/phoneScreenshots/3.jpg" width="250">](metadata/en-US/images/phoneScreenshots/3.jpg)
[<img src="metadata/en-US/images/phoneScreenshots/4.jpg" width="250">](metadata/en-US/images/phoneScreenshots/4.jpg)
[<img src="metadata/en-US/images/phoneScreenshots/5.jpg" width="250">](metadata/en-US/images/phoneScreenshots/5.jpg)
[<img src="metadata/en-US/images/phoneScreenshots/6.jpg" width="250">](metadata/en-US/images/phoneScreenshots/6.jpg)
[<img src="metadata/en-US/images/phoneScreenshots/7.jpg" width="380">](metadata/en-US/images/phoneScreenshots/7.jpg)
[<img src="metadata/en-US/images/phoneScreenshots/8.jpg" width="380">](metadata/en-US/images/phoneScreenshots/8.jpg)

  
Development
===========

Tools required:

- Git 
- Android Studio
- Android SDK
- NDK (with CMake)
- For vcpkg (depending on your platform): curl, zip, unzip, tar, pkg-config, a C++ compiler

To get started, simply clone the repo and initialize submodules:

```bash
git clone https://github.com/gujjwal00/avnc.git
cd avnc
git submodule update --init --depth 1
```

Now you can import the project in Android Studio, or build it directly from terminal.

Read [Architecture.kt](app/src/main/java/com/gaurav/avnc/Architecture.kt) (preferably in
Android Studio) to know more about the code.

> [!TIP]
> AVNC uses [vcpkg](https://learn.microsoft.com/en-us/vcpkg/) to manage C/C++ dependencies.
> `vcpkg` downloads & builds these dependencies on first run.
> So the first time you build/configure AVNC, it can take a lot of time.
> If you face an error, try adding `android.native.buildOutput=verbose` to `gradle.properties` in project root.


##
You can translate AVNC on [Weblate](https://hosted.weblate.org/engage/avnc/).

[<img src="https://hosted.weblate.org/widgets/avnc/-/open-graph.png" alt="Translation status" height="200" />](https://hosted.weblate.org/engage/avnc/)


## Credits

- Authors of libraries AVNC depends on (LibVNCClient, libjpeg-turbo, wolfSSL, sshlib, leakcanary etc.)
- Contributors for reporting issues, providing fixes
- Contributors for translating AVNC, and [Weblate](https://weblate.org/) for translation hosting
- [Browserstack](https://www.browserstack.com/) for providing testing infrastructure