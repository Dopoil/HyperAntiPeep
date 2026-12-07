package android.hardware.face;

import android.hardware.biometrics.CryptoObject;
import android.os.CancellationSignal;
import android.os.Handler;

import java.util.List;

/**
 * Compile-only stub for HyperOS {@code android.hardware.face.BaseMiuiFaceManager}
 * (registered in {@code SystemServiceRegistryImpl} as {@code "miui_face"}).
 * Verified against HyperOS 3.0.3 (Android 15) {@code miui-framework.jar}.
 * Never packaged into the APK DEX.
 */
public abstract class BaseMiuiFaceManager {
    public abstract void authenticate(
            CryptoObject crypto,
            CancellationSignal cancel,
            int flags,
            FaceManager.AuthenticationCallback callback,
            Handler handler
    );

    public abstract void authenticate(
            CryptoObject crypto,
            CancellationSignal cancel,
            int flags,
            FaceManager.AuthenticationCallback callback,
            Handler handler,
            int userId
    );

    public abstract boolean hasEnrolledTemplates();

    public abstract boolean hasEnrolledTemplates(int userId);

    public abstract List<?> getEnrolledFaces();

    public abstract boolean isHardwareDetected();

    public abstract boolean isFaceFeatureEnabled();

    public abstract void preInitAuthen();
}
