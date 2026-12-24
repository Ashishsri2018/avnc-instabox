# Code review: today's commits (`5ae5f23`..`66af2ae`)

Static review of the Instabox/Freestyle provider feature. No JDK/Gradle was available in the review environment and git submodules were not initialized, so nothing was compiled or executed.

## High

1. **Freestyle drops the saved VNC password** — `app/src/main/java/com/gaurav/avnc/provider/freestyle/FreestyleProvider.kt` (line 172)
   `prepared()` hard-codes `vncPassword = ""` and never receives `secrets`. Instabox and Manual both pass `secrets.vncPassword.orEmpty()`. For a password-protected VNC server on a Freestyle VM, the saved password is silently ignored and the user gets the RFB login prompt instead. Pass `secrets.vncPassword.orEmpty()` through `prepare()` -> `prepared()` and add a test.

2. **Switching connector while editing keeps the old provider's API URL / defaults** — `app/src/main/java/com/gaurav/avnc/ui/provider/ProviderActivity.kt` (lines 293-308)
   `updateConnector()` only applies `defaults(choice).apiBaseUrl` (and Freestyle `sshHost`/`sshUsername`) inside `if (id == null)`. When editing a saved connection, changing e.g. Freestyle -> Instabox keeps `https://api.freestyle.sh` as the endpoint; the Instabox client will then send the Instabox key via `X-API-Key` to the Freestyle host (or Freestyle -> Instabox sends the Freestyle key as `Bearer` to Instabox). Manual -> Freestyle leaves `apiBaseUrl` empty and fails validation. Connector-owned defaults should be refreshed on every connector change, and connector-incompatible secrets should be cleared or explicitly retained.

## Medium

3. **Duplicate `inPiPMode` observers on every provider retry** — `app/src/main/java/com/gaurav/avnc/viewmodel/VncViewModel.kt` (line 326)
   `initConnection()` calls `inPiPMode.observeForever { ... }`, and `scheduleProviderRetry()` now calls `initConnection(profile)` repeatedly on the *same* ViewModel. Each retry registers another observer that is never removed (leak + repeated `resetZoom()`), unlike normal profiles where reconnect always creates a new ViewModel. Register it once (e.g. in init/onCreate) or remove it before re-registering.

4. **`awaitTerminalOperation()` can busy-spin** — `app/src/main/java/com/gaurav/avnc/provider/instabox/InstaboxProvisioner.kt` (lines 128-143)
   Commit `ab6e732` removed the inter-poll `wait()` and now loops immediately after `api.awaitOperation(...)`. That relies on the server honoring `?wait=25s`. If the endpoint returns immediately with a non-terminal state (or a proxy/timeout returns quickly), this becomes a tight request loop for up to the 180s operation deadline. A small minimum delay/backoff when the long-poll returns in much less than its expected wait window would make this safe.

5. **Malformed error bodies bypass transient retry/`Retry-After` handling** — `app/src/main/java/com/gaurav/avnc/provider/instabox/HttpProviderApi.kt` (lines 62-66), `app/src/main/java/com/gaurav/avnc/provider/instabox/ProviderProtocolApi.kt` (lines 64-65), `app/src/main/java/com/gaurav/avnc/provider/freestyle/FreestyleProvider.kt` (lines 296-303)
   `ProviderHttpException.from { decode... }` throws `IllegalStateException("Malformed provider error response")` if the body isn't the expected JSON envelope. That happens *before* `InstaboxException` is created, so a 429/500/502/503/504 with an empty/HTML body (common from proxies) is never classified as retryable by `isRetryable()` and the `Retry-After` header is lost. Fall back to an error envelope seeded from the HTTP status/Retry-After when decoding fails.

6. **Async lease revocation races with the next prepare** — `app/src/main/java/com/gaurav/avnc/provider/ProviderConnection.kt` (lines 46-52), `app/src/main/java/com/gaurav/avnc/ui/vnc/VncActivity.kt` (lines 246-264)
   `releaseLease()` fire-and-forgets `revoke()` on `leaseScope`. On Reconnect, `disconnectProvider()` -> `release()` starts revoking identity I1, while the new activity can immediately call `FreestyleProvider.prepare(forceTokenRefresh = false)`, load the still-persisted lease for I1, and reuse its token — then the in-flight `deleteIdentity(I1)` deletes the identity the new session is using. It usually self-heals via the one automatic auth refresh, but it causes a failed connection/consumed refresh and leaves a leak if the new session doesn't retry. Await/complete the store clear (and preferably revocation) before a subsequent prepare can reuse the lease.

7. **Editor loses/overwrites state on rotation and while loading an existing record** — `app/src/main/java/com/gaurav/avnc/ui/provider/ProviderActivity.kt` (lines 164-198, 269-291)
   `ProviderEditorActivity` doesn't persist `selectedConnectorIndex`, `selectedAuthIndex`, `advancedExpanded`, `busy`, etc., and for an existing record `populate()` re-reads and overwrites the form asynchronously. Rotating after editing (or after switching connector/auth) resets selections and can overwrite user edits with stored values. Also, controls remain enabled until `repository.read()` finishes, so a fast Save can write defaults over a stored connection. Additionally, `chooseMachine()` awaits a `CompletableDeferred` inside a dialog tied to the activity; rotating while the dialog is shown cancels the coroutine and can leak the dialog.

## Low / edge cases

8. **Corrupted Freestyle lease breaks prepare/delete** — `app/src/main/java/com/gaurav/avnc/provider/ProviderFreestyleLeaseStore.kt` (lines 17-20, 29-36)
   `load()` and `clear()` call `json.decodeFromString` without the `runCatching` that `ProviderTokenCache.load()` uses. A corrupted/incompatible encrypted lease makes every Freestyle prepare fail and can make `ProviderRepository.delete()` throw after already removing the provider entry. Treat undecodable leases as absent and clear them.

9. **`ProviderTokenCache.clear()` uses `apply()`** — `app/src/main/java/com/gaurav/avnc/provider/ProviderTokenCache.kt` (lines 25-27)
   Every other credential persistence path uses `commit()` and fails loudly; `clear()` is asynchronous. If the process dies after a forced refresh/delete, a stale cached token can survive. Use `commit()` for consistency.

10. **Editing/deleting leaves orphaned token/lease entries and remote Freestyle identities** — `app/src/main/java/com/gaurav/avnc/provider/ProviderRepository.kt` (lines 51-82), `app/src/main/java/com/gaurav/avnc/provider/ProviderRegistry.kt` (lines 218-219)
    `cacheScope` includes connector, base URL, machine ID, and a hash of the API key. When an edit changes any of those, `save()` writes under the new scope without clearing the old token/lease, and `delete()` only clears the current scope. For Freestyle, the old temporary identity is never revoked (delete only clears local storage), despite the delete dialog/README implying revocation where possible. Also `delete()` removes the provider entry before clearing caches; a cache-clear failure leaves the UI flow un-emitted.

11. **`StoredProvider` equality always false** — `app/src/main/java/com/gaurav/avnc/provider/ProviderRegistry.kt` (lines 44-53), `app/src/main/java/com/gaurav/avnc/ui/provider/ProviderActivity.kt` (lines 125-129)
    `ProviderSecrets` is a plain class without `equals`/`hashCode`, so `StoredProvider` data-class equality is reference-based and `Adapter.replace()` always calls `notifyDataSetChanged()` after `readAll()` re-decodes fresh instances. Minor (defeats the diff check), but easy to fix by making `ProviderSecrets` a `data class` (it already overrides `toString`).

12. **`prepareMachine()` catches exceptions from `awaitTerminalOperation()` too** — `app/src/main/java/com/gaurav/avnc/provider/instabox/InstaboxProvisioner.kt` (lines 77-95)
    The `catch (InstaboxException)` treats any `operation_conflict` from the await/long-poll path as a conflict from `start`/`resume` and starts a new `awaitTerminalOperation` with a fresh 180s deadline. Narrow the catch to the start/resume request (or distinguish failures produced by `operationFailure()`), otherwise a failed/conflicting operation whose error code is `operation_conflict` can loop.
