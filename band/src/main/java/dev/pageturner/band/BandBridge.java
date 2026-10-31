package dev.pageturner.band;

/**
 * Placeholder for the Mi Band bridge.
 *
 * The band cannot reach the Kindle directly (no Bluetooth on the device, no USB
 * host mode), so this module will receive BLE events on the phone and forward
 * them through {@link dev.pageturner.core.Protocol}.
 *
 * Nothing is implemented yet — see band/README.md for the open questions.
 */
public final class BandBridge {

    private BandBridge() {
    }

    /** True once a real BLE implementation exists. */
    public static boolean isSupported() {
        return false;
    }
}
