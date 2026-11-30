import unittest
from email_e2e_diagnostics import checkpoint_markers, crash_summary, instrumentation_result


class CheckpointMarkersTest(unittest.TestCase):
    def test_keeps_allowed_fields_and_discards_secrets(self):
        output = 'Authorization: Bearer secret\nEMAIL_E2E_DIAGNOSTIC {"currentPid":7,"token":"secret","dom":{"value":"empty","count":1,"origin":"http://127.0.0.1:8848","path":"/secret?token=x","other":"secret"}}\n'
        result = checkpoint_markers(output)
        self.assertEqual(result, [{'currentPid': 7, 'dom': {'value': 'empty', 'count': 1, 'origin': 'http://127.0.0.1:8848'}}])
        self.assertNotIn('secret', str(result))

    def test_ignores_invalid_marker(self):
        self.assertEqual(checkpoint_markers('EMAIL_E2E_DIAGNOSTIC {bad}\n'), [])

    def test_phase_and_history_are_allowlisted(self):
        output = 'INSTRUMENTATION_STATUS: rownd_e2e=EMAIL_E2E_DIAGNOSTIC {"phase":"rendered","history":[{"value":"empty"},{"value":"secret-token","callback":"parsed"}]}\n'
        self.assertEqual(checkpoint_markers(output), [{'phase': 'rendered', 'history': [{'value': 'empty'}, {'callback': 'parsed'}]}])


class InstrumentationResultTest(unittest.TestCase):
    def test_keeps_plain_short_message_and_code(self):
        output = 'INSTRUMENTATION_RESULT: shortMsg=Process crashed.\r\nINSTRUMENTATION_CODE: 0\r\n'
        self.assertEqual(instrumentation_result(output), {'shortMsg': 'Process crashed.', 'code': 0})

    def test_withholds_short_message_with_details(self):
        output = 'INSTRUMENTATION_RESULT: shortMsg=java.lang.IllegalStateException: token=secret\nINSTRUMENTATION_FAILED: x\n'
        result = instrumentation_result(output)
        self.assertEqual(result, {'shortMsg': '<withheld>', 'failed': True})


class CrashSummaryTest(unittest.TestCase):
    def test_keeps_structure_and_drops_messages(self):
        logcat = '\n'.join([
            '--------- beginning of crash',
            '11-30 10:00:00.000  1234  1234 E AndroidRuntime: FATAL EXCEPTION: main',
            '11-30 10:00:00.000  1234  1234 E AndroidRuntime: Process: io.rownd.rowndtestsandbox.app.local, PID: 1234',
            '11-30 10:00:00.000  1234  1234 E AndroidRuntime: java.lang.IllegalStateException: user secret@example.com token=abc',
            '11-30 10:00:00.000  1234  1234 E AndroidRuntime: \tat io.rownd.android.RowndWebViewClient.showErrorPage(RowndWebView.kt:42)',
            '11-30 10:00:00.000  1234  1234 E AndroidRuntime: Caused by: java.lang.RuntimeException: secret',
            '11-30 10:00:00.000  1234  1234 F libc    : Fatal signal 6 (SIGABRT), code -1 in tid 1234 (secret)',
        ])
        summary = crash_summary(logcat)
        self.assertEqual(summary, [
            'FATAL EXCEPTION: main',
            'Process: io.rownd.rowndtestsandbox.app.local, PID: 1234',
            'java.lang.IllegalStateException',
            '    at io.rownd.android.RowndWebViewClient.showErrorPage(RowndWebView.kt:42)',
            'Caused by: java.lang.RuntimeException',
            'Fatal signal 6 (SIGABRT)',
        ])
        self.assertNotIn('secret', str(summary))

    def test_truncates(self):
        logcat = '\n'.join(['\tat a.b.C.d(C.kt:1)'] * 5)
        self.assertEqual(crash_summary(logcat, limit=2), ['    at a.b.C.d(C.kt:1)', '    at a.b.C.d(C.kt:1)', '... truncated'])


if __name__ == '__main__':
    unittest.main()
