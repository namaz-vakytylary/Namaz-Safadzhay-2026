#!/usr/bin/env python3
"""Fail on unintended release components, flags or permissions after manifest merge."""
from pathlib import Path
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
path = ROOT / 'app/build/intermediates/merged_manifests/release/processReleaseManifest/AndroidManifest.xml'
root = ET.parse(path).getroot()
A = '{http://schemas.android.com/apk/res/android}'
assert root.get('package') == 'ru.namaz.safadzhay.test'
app = root.find('application')
assert app.get(A + 'debuggable', 'false') == 'false'
assert app.get(A + 'testOnly', 'false') == 'false'
assert app.get(A + 'allowBackup') == 'false'
assert app.get(A + 'fullBackupContent') == 'false'
assert app.get(A + 'dataExtractionRules') == '@xml/data_extraction_rules'
assert app.get(A + 'backupAgent') is None
extraction = ET.parse(ROOT / 'app/src/main/res/xml/data_extraction_rules.xml').getroot()
assert extraction.tag == 'data-extraction-rules'
assert [e.tag for e in extraction] == ['cloud-backup', 'device-transfer']
domains = {'root', 'file', 'database', 'sharedpref', 'external',
           'device_root', 'device_file', 'device_database', 'device_sharedpref'}
for mode in extraction:
    assert len(mode) == len(domains)
    assert {e.get('domain') for e in mode} == domains
    assert all(e.tag == 'exclude' and e.get('path') == '.' for e in mode)
assert app.get(A + 'usesCleartextTraffic') == 'false'
expected = {
    ('activity', 'ru.rustore.sdk.activitylauncher.RuStoreActivityLauncher'): ('false', None),
    ('service', 'ru.rustore.sdk.metrics.internal.presentation.SendMetricsEventJobService'): ('false', 'android.permission.BIND_JOB_SERVICE'),
    ('activity', 'ru.namaz.safadzhay.MainActivity'): ('true', None),
    ('activity', 'ru.namaz.safadzhay.PrayerWidgetSettingsActivity'): ('true', None),
    ('receiver', 'ru.namaz.safadzhay.CompactPrayerWidget'): ('false', None),
    ('receiver', 'ru.namaz.safadzhay.SchedulePrayerWidget'): ('false', None),
    ('receiver', 'ru.namaz.safadzhay.PrayerNotificationReceiver'): ('false', None),
    ('receiver', 'ru.namaz.safadzhay.PrayerBootReceiver'): ('false', None),
    ('receiver', 'androidx.profileinstaller.ProfileInstallReceiver'): ('true', 'android.permission.DUMP'),
    ('provider', 'androidx.startup.InitializationProvider'): ('false', None),
}
components = [e for e in app if e.tag in {'activity', 'activity-alias', 'receiver', 'service', 'provider'}]
assert {(e.tag, e.get(A + 'name')) for e in components} == set(expected)
for e in components:
    assert (e.get(A + 'exported'), e.get(A + 'permission')) == expected[e.tag, e.get(A + 'name')]
    assert e.get(A + 'debuggable', 'false') == 'false'
    assert e.get(A + 'grantUriPermissions', 'false') == 'false'
    assert e.get(A + 'testOnly', 'false') == 'false'
    assert not e.findall('intent-filter/data'), 'Unexpected deep link or URI scheme'
activity = app.find("activity[@{http://schemas.android.com/apk/res/android}name='ru.namaz.safadzhay.MainActivity']")
filters = activity.findall('intent-filter')
assert len(filters) == 1
assert {e.get(A + 'name') for e in filters[0].findall('action')} == {'android.intent.action.MAIN'}
assert {e.get(A + 'name') for e in filters[0].findall('category')} == {'android.intent.category.LAUNCHER'}
def actions(component):
    return {action.get(A + 'name') for action in component.findall('intent-filter/action')}

widget_settings = app.find(f"activity[@{A}name='ru.namaz.safadzhay.PrayerWidgetSettingsActivity']")
assert actions(widget_settings) == {'android.appwidget.action.APPWIDGET_CONFIGURE'}
assert not widget_settings.findall('intent-filter/category')
for name, resource in (
    ('CompactPrayerWidget', '@xml/prayer_widget_compact_info'),
    ('SchedulePrayerWidget', '@xml/prayer_widget_schedule_info'),
):
    receiver = app.find(f"receiver[@{A}name='ru.namaz.safadzhay.{name}']")
    assert actions(receiver) == {'android.appwidget.action.APPWIDGET_UPDATE'}
    rule = receiver.find(f"meta-data[@{A}name='android.appwidget.provider']")
    assert rule.get(A + 'resource') == resource

permissions = {e.get(A + 'name') for e in root.findall('uses-permission')}
assert permissions == {'android.permission.' + name for name in (
    'INTERNET', 'ACCESS_NETWORK_STATE', 'POST_NOTIFICATIONS', 'VIBRATE', 'RECEIVE_BOOT_COMPLETED',
    'SCHEDULE_EXACT_ALARM', 'ACCESS_COARSE_LOCATION', 'ACCESS_FINE_LOCATION')
} | {'ru.namaz.safadzhay.test.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION'}
permission = root.find('permission')
assert permission.get(A + 'name') == 'ru.namaz.safadzhay.test.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION'
assert permission.get(A + 'protectionLevel') == 'signature'
print('PASS merged release manifest: identity, private receivers/provider, permission-gated profile receiver, launcher, flags, permissions and backup exclusions')
