package com.logicrealm.rivune;

import android.app.Activity;
import android.content.Context;
import android.os.CancellationSignal;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.credentials.ClearCredentialStateRequest;
import androidx.credentials.Credential;
import androidx.credentials.CredentialManager;
import androidx.credentials.CredentialManagerCallback;
import androidx.credentials.CustomCredential;
import androidx.credentials.GetCredentialRequest;
import androidx.credentials.GetCredentialResponse;
import androidx.credentials.exceptions.ClearCredentialException;
import androidx.credentials.exceptions.GetCredentialCancellationException;
import androidx.credentials.exceptions.GetCredentialException;
import androidx.credentials.exceptions.NoCredentialException;

import com.google.android.gms.common.ConnectionResult;
import com.google.android.gms.common.GoogleApiAvailability;
import com.google.android.libraries.identity.googleid.GetGoogleIdOption;
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential;
import com.google.android.libraries.identity.googleid.GoogleIdTokenParsingException;
import com.google.firebase.auth.AuthCredential;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseUser;
import com.google.firebase.auth.GoogleAuthProvider;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * Native "Continue with Google": Android's account sheet (Credential Manager) instead of the
 * system browser. The Google token is exchanged with Firebase, so the person ends up as the same
 * Firebase user as on the website, and the page then sends the Firebase ID token to auth.php
 * exactly as the web sign-in does. Nothing here talks to the RIVUNE server.
 */
final class NativeGoogleAuth {
    private static final String TAG = "RivuneGoogleAuth";

    interface Callback {
        /** Always called on the main thread, once. */
        void onResult(JSONObject result);
    }

    private NativeGoogleAuth() {}

    /** Needs Google Play services; phones without them keep the browser sign-in. */
    static boolean isAvailable(Context context) {
        try {
            return GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context)
                    == ConnectionResult.SUCCESS;
        } catch (RuntimeException error) {
            return false;
        }
    }

    static void signIn(Activity activity, Callback callback) {
        final Callback done = once(callback);
        try {
            CredentialManager manager = CredentialManager.create(activity);
            GetGoogleIdOption option = new GetGoogleIdOption.Builder()
                    .setFilterByAuthorizedAccounts(false) // offer every Google account, not only used ones
                    .setServerClientId(activity.getString(R.string.default_web_client_id))
                    .setAutoSelectEnabled(false)
                    .build();
            GetCredentialRequest request = new GetCredentialRequest.Builder()
                    .addCredentialOption(option)
                    .build();
            manager.getCredentialAsync(activity, request, new CancellationSignal(),
                    ContextCompat.getMainExecutor(activity),
                    new CredentialManagerCallback<GetCredentialResponse, GetCredentialException>() {
                        @Override
                        public void onResult(GetCredentialResponse response) {
                            exchange(response.getCredential(), done);
                        }

                        @Override
                        public void onError(@NonNull GetCredentialException error) {
                            done.onResult(failure(error));
                        }
                    });
        } catch (RuntimeException error) {
            Log.w(TAG, "Could not start Google sign-in", error);
            done.onResult(error("unavailable"));
        }
    }

    /** Signs out of Firebase and forgets the chosen Google account on this device. */
    static void signOut(Activity activity) {
        try {
            FirebaseAuth.getInstance().signOut();
        } catch (RuntimeException ignored) {
            // Firebase not initialised: nothing to sign out of.
        }
        try {
            CredentialManager.create(activity).clearCredentialStateAsync(
                    new ClearCredentialStateRequest(), new CancellationSignal(),
                    ContextCompat.getMainExecutor(activity),
                    new CredentialManagerCallback<Void, ClearCredentialException>() {
                        @Override
                        public void onResult(Void unused) { }

                        @Override
                        public void onError(@NonNull ClearCredentialException error) { }
                    });
        } catch (RuntimeException ignored) {
            // Best effort.
        }
    }

    private static void exchange(Credential credential, Callback done) {
        if (!(credential instanceof CustomCredential)
                || !GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL.equals(credential.getType())) {
            done.onResult(error("unsupported"));
            return;
        }
        final String googleToken;
        try {
            googleToken = GoogleIdTokenCredential.createFrom(credential.getData()).getIdToken();
        } catch (GoogleIdTokenParsingException error) {
            done.onResult(error("unsupported"));
            return;
        }
        AuthCredential firebaseCredential = GoogleAuthProvider.getCredential(googleToken, null);
        FirebaseAuth.getInstance().signInWithCredential(firebaseCredential)
                .addOnFailureListener(error -> {
                    Log.w(TAG, "Firebase rejected the Google credential", error);
                    done.onResult(error("firebase"));
                })
                .addOnSuccessListener(result -> {
                    final FirebaseUser user = result.getUser();
                    if (user == null) {
                        done.onResult(error("firebase"));
                        return;
                    }
                    user.getIdToken(true)
                            .addOnFailureListener(error -> done.onResult(error("firebase")))
                            .addOnSuccessListener(token -> {
                                String idToken = token.getToken();
                                if (idToken == null || idToken.isEmpty()) {
                                    done.onResult(error("firebase"));
                                    return;
                                }
                                try {
                                    JSONObject profile = new JSONObject();
                                    profile.put("name", user.getDisplayName() == null ? "" : user.getDisplayName());
                                    profile.put("email", user.getEmail() == null ? "" : user.getEmail());
                                    profile.put("photoURL", user.getPhotoUrl() == null ? "" : user.getPhotoUrl().toString());
                                    JSONObject ok = new JSONObject();
                                    ok.put("ok", true);
                                    ok.put("idToken", idToken);
                                    ok.put("profile", profile);
                                    done.onResult(ok);
                                } catch (JSONException impossible) {
                                    done.onResult(error("firebase"));
                                }
                            });
                });
    }

    private static JSONObject failure(GetCredentialException cause) {
        if (cause instanceof GetCredentialCancellationException) return error("cancelled");
        if (cause instanceof NoCredentialException) return error("no_account");
        Log.w(TAG, "Credential Manager failed: " + cause.getType(), cause);
        // The usual cause during setup is an app signature that Firebase does not know yet.
        return error("setup");
    }

    private static JSONObject error(String code) {
        JSONObject result = new JSONObject();
        try {
            result.put("ok", false);
            result.put("code", code);
        } catch (JSONException ignored) {
            // Constant keys.
        }
        return result;
    }

    private static Callback once(Callback callback) {
        final boolean[] fired = {false};
        return result -> {
            if (fired[0]) return;
            fired[0] = true;
            callback.onResult(result);
        };
    }
}
