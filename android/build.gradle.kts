plugins { id("com.android.application") version "9.4.0" apply false }

// Build output stays outside Google Drive.
val outside = File(System.getProperty("user.home"), "upscaler-build/android")
allprojects { layout.buildDirectory.set(File(outside, if (path == ":") "root" else name)) }
