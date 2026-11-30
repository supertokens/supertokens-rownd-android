#!/usr/bin/env bash
set -u

bash test-server/provision-ci-webview.sh || exit 1
adb shell dumpsys webviewupdate
adb logcat -b crash -c || true
status=0
./gradlew :android:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=io.rownd.android.WebViewCapabilityInstrumentedTest || status=$?
adb logcat -d -s RowndWebViewPreflight:I '*:S'
npm run test:integration || status=$?
if [ "$status" -ne 0 ]; then
  results=android/build/outputs/androidTest-results
  mkdir -p "$results"
  echo "Crash buffer (also saved to $results/crash-logcat.txt):"
  adb logcat -d -b crash -v threadtime | tee "$results/crash-logcat.txt" || true
fi
exit "$status"
