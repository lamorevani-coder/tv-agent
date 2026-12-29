package org.tvagent;

import android.content.Context;
import android.util.Base64;

import org.tvagent.capsule.Capsule;
import org.tvagent.capsule.X25519;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;

/** The capsule key pair (0.3.5): a dedicated X25519 pair, separate
 *  from every other key in the system (in particular it has nothing
 *  to do with the module-catalog signing key, which never touches
 *  the device at all).
 *
 *  Generated once, at first need, from SecureRandom. The private key
 *  is stored only in the app's own SharedPreferences (internal
 *  storage, MODE_PRIVATE) via Prefs; the public key is published to
 *  the relay in capabilities as capsule_pubkey (base64). */
public final class CapsuleKeys {
    private CapsuleKeys() { }

    private static byte[] decode(String b64) {
        if (b64 == null || b64.isEmpty()) return null;
        try {
            byte[] raw = Base64.decode(b64, Base64.NO_WRAP);
            return raw.length == 32 ? raw : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** The private key, generating and persisting the pair on first
     *  use. Synchronized so two racing callers cannot mint two pairs. */
    public static synchronized byte[] privateKey(Context ctx) {
        byte[] priv = decode(Prefs.capsulePrivKey(ctx));
        if (priv != null) return priv;
        byte[] fresh = new byte[32];
        new SecureRandom().nextBytes(fresh);
        byte[] pub = X25519.publicKey(fresh);
        Prefs.saveCapsuleKey(ctx,
                Base64.encodeToString(fresh, Base64.NO_WRAP),
                Base64.encodeToString(pub, Base64.NO_WRAP));
        return fresh;
    }

    /** The public key as base64, generating the pair on first use. */
    public static synchronized String publicKeyB64(Context ctx) {
        String pub = Prefs.capsulePubKey(ctx);
        if (pub == null || pub.isEmpty() || decode(pub) == null) {
            privateKey(ctx);
            pub = Prefs.capsulePubKey(ctx);
        }
        return pub;
    }

    /** True when a usable pair already exists (no generation). */
    public static synchronized boolean hasKey(Context ctx) {
        return decode(Prefs.capsulePrivKey(ctx)) != null
                && decode(Prefs.capsulePubKey(ctx)) != null;
    }

    /** Capsule.NonceStore backed by SharedPreferences: the last
     *  MAX_RECENT_NONCES accepted capsule nonces, oldest first. */
    public static Capsule.NonceStore nonceStore(final Context ctx) {
        return new Capsule.NonceStore() {
            @Override public List<String> recentNonces() {
                return new ArrayList<>(Prefs.capsuleRecentNonces(ctx));
            }
            @Override public void saveRecentNonces(List<String> nonces) {
                Prefs.saveCapsuleRecentNonces(ctx, nonces);
            }
        };
    }
}
