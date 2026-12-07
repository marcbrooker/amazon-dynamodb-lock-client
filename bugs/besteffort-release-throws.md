# A bestEffort release throws on service errors

**Severity:** Low (an exception the documentation says is ignored)
**Property:** P16
**Status:** fixed on this fork
**Found by:** Specular (candidate D-15); confirmed by the simulation's P16 check (lossy seed 107, throttling)

## What happens

`ReleaseLockOptions.withBestEffort` says "any exception when calling DynamoDB will be ignored". `releaseLock` caught
only `SdkClientException`, so throttling, HTTP 500 and HTTP 503 (`AwsServiceException`s) propagated.

## Reproduction

`verification/src/test/java/com/amazonaws/services/dynamodbv2/BugScenarioTest.java#aBestEffortReleaseIgnoresServiceErrors`.

## Fix

With `bestEffort`, `releaseLock` ignores any `SdkException`.
