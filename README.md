# ARAM-TEK / ISP Manager

تطبيق Android لإدارة MikroTik RouterOS v7، مع خادم Node.js/SQLite ولوحة مالك واتصال WireGuard.
Android application (Kotlin + Jetpack Compose), Node.js server, and Ubuntu deployment tooling.

## التوثيق
- [قائمة اعتماد الإصدار والتقرير النهائي للمراحل العشر](docs/release-readiness-ar.md)
- [توقيع تطبيق الإنتاج بالمفتاح الرسمي](docs/release-signing.md)
- [نشر APK والتحقق من الهوية](docs/apk-publishing-ar.md)
- [ضوابط إزالة الراوتر والاستبدال](docs/router-lifecycle-integrity-ar.md)
- [نسخ الخادم واستعادته في عزلة](deploy/RECOVERY-AR.md)
- [تحديث الخادم الكامل](docs/recovery-108-ar.md)
- [دليل تشغيل WireGuard](docs/ubuntu-wireguard-ar.md)

## التطوير المحلي
افتح المشروع في Android Studio باستخدام JDK 17 وGradle 8.9. استخدم إعدادات الاختبار الخاصة بك، ولا تدخل بيانات الإنتاج أو مفتاح توقيع الإنتاج في المستودع.
- `gradle testDebugUnitTest testReleaseUnitTest assembleRelease` — بناء محلي غير موقّع إن لم تُضبط بيانات توقيع.
- `cd server && npm test` — Node.js 22.13+ أو 24.
- `cd deploy && python3 -B -m unittest test_hub test_socket test_release_workflows` — فحص متحكم WireGuard وضوابط الإصدار.

لا تشغّل سكربتات نشر على جهاز الإنتاج لمجرد نجاح الاختبارات. إعداد أو استعادة راوتر يجب اختباره باستخدام إدارة محلية ونسخ مستقلة. اتبع دليل الإصدار للموافقة والتوقيع والنشر اليدوي.
