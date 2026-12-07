package android.hardware.face;

import android.hardware.biometrics.BiometricAuthenticator;
import android.hardware.biometrics.CryptoObject;
import android.os.CancellationSignal;
import android.os.Handler;

import java.util.List;

/**
 * Compile-only stub for Android hidden API {@code android.hardware.face.FaceManager}.
 * Never packaged into the APK DEX.
 */
public class FaceManager {
    public static class AuthenticationResult {
        public CryptoObject getCryptoObject() {
            throw new RuntimeException("Stub!");
        }

        public int getUserId() {
            throw new RuntimeException("Stub!");
        }

        public boolean isStrongBiometric() {
            throw new RuntimeException("Stub!");
        }
    }

    public abstract static class AuthenticationCallback
            extends BiometricAuthenticator.AuthenticationCallback {
        public AuthenticationCallback() {
            super();
        }

        @Override
        public void onAuthenticationError(int errorCode, CharSequence errString) {
        }

        @Override
        public void onAuthenticationHelp(int helpCode, CharSequence helpString) {
        }

        public void onAuthenticationSucceeded(AuthenticationResult result) {
        }

        @Override
        public void onAuthenticationFailed() {
        }

        @Override
        public void onAuthenticationAcquired(int acquireInfo) {
        }
    }

    public void authenticate(
            CryptoObject crypto,
            CancellationSignal cancel,
            AuthenticationCallback callback,
            Handler handler,
            int userId
    ) {
        throw new RuntimeException("Stub!");
    }

    public boolean hasEnrolledTemplates() {
        throw new RuntimeException("Stub!");
    }

    public boolean hasEnrolledTemplates(int userId) {
        throw new RuntimeException("Stub!");
    }

    public List<?> getEnrolledFaces() {
        throw new RuntimeException("Stub!");
    }

    public List<?> getEnrolledFaces(int userId) {
        throw new RuntimeException("Stub!");
    }

    public boolean isHardwareDetected() {
        throw new RuntimeException("Stub!");
    }
}
