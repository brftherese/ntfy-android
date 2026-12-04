package io.rebble.pebblekit2.common;

import io.rebble.pebblekit2.common.SendDataCallback;

// PebbleKit Android 2's service interface (pebble-dev/PebbleKitAndroid2, common module), copied as is.
interface UniversalRequestResponse {
    void request(in Bundle data, in SendDataCallback callback);
}
