package de.schliweb.makeacopy;

import android.content.SharedPreferences;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import dagger.hilt.android.AndroidEntryPoint;
import java.util.function.Function;

/**
 * Empty {@link AndroidEntryPoint} activity used exclusively by instrumented tests so that Hilt
 * fragments can be launched via {@code FragmentScenario} without crashing.
 */
@AndroidEntryPoint
public class HiltTestActivity extends AppCompatActivity {

  /**
   * Opens the preference files in place of the app's own, so that a test cannot touch the settings
   * of a real install; {@code null} opens the app's own.
   */
  @Nullable public static volatile Function<String, SharedPreferences> preferences;

  @Override
  public SharedPreferences getSharedPreferences(String name, int mode) {
    Function<String, SharedPreferences> files = preferences;
    return files != null ? files.apply(name) : super.getSharedPreferences(name, mode);
  }
}
