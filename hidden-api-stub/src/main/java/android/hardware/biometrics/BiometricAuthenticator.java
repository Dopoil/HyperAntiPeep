package android.hardware.biometrics;

/**
 * Compile-only stub for Android hidden API {@code android.hardware.biometrics.BiometricAuthenticator}.
 * Never packaged into the APK DEX.
 */
public interface BiometricAuthenticator {
    abstract class AuthenticationCallback {
        public void onAuthenticationError(int errorCode, CharSequence errString) {
            throw new RuntimeException("Stub!");
        }

        public void onAuthenticationHelp(int helpCode, CharSequence helpString) {
            throw new RuntimeException("Stub!");
        }

        public void onAuthenticationFailed() {
            throw new RuntimeException("Stub!");
        }

        public void onAuthenticationAcquired(int acquireInfo) {
            throw new RuntimeException("Stub!");
        }
    }
}
