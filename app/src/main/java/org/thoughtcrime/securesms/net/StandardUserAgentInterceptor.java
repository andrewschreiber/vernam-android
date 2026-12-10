package org.thoughtcrime.securesms.net;

import android.os.Build;

import org.thoughtcrime.securesms.BuildConfig;

/**
 * The user agent that should be used by default -- includes app name, version, etc.
 */
public class StandardUserAgentInterceptor extends UserAgentInterceptor {

  public static final String USER_AGENT = chat.vernam.VernamUserAgent.build(BuildConfig.VERSION_NAME, Build.VERSION.SDK_INT); // VERNAM: Signal's format plus " Vernam/<version>"

  public StandardUserAgentInterceptor() {
    super(USER_AGENT);
  }
}
