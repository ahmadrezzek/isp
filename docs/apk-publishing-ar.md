# تجهيز نشر التطبيقات على Ubuntu

قبل تحديث الخادم جهّز أداتي apksigner وaapt وبيئة Java المتوافقة. استخدم مجلداً مطلقاً موثوقاً لا يستطيع حساب الخدمة تعديله. تحقّق من أن الحساب isp يستطيع تشغيل الأداتين وقراءة نسخة رسمية سابقة موثوقة.

استخرج بصمة شهادة التوقيع من ملخص بناء الإصدار الرسمي السابق وطابقها مع نتيجة الأمر التالي على الملف نفسه. لا تستخدم بصمة ملف APK أو نسخة الاختبارات.

```bash
apksigner verify --verbose --print-certs ARAM-TEK-1.0.9.apk
aapt dump badging ARAM-TEK-1.0.9.apk | head -1
```

اضبط APK_SIGNER_SHA256 في /etc/isp/server.env بقيمة certificate SHA-256 digest المكونة من 64 خانة، واضبط ANDROID_TOOLS_DIR على المجلد الذي يحتوي الأداتين. المسار الافتراضي /usr/bin. لا تنقل مفتاح التوقيع الخاص إلى الخادم.

اختبر الإعداد من مجلد الخادم الجديد قبل تشغيله، مع استبدال المسار بالقيمة الفعلية وإدخال الاسم والرقم من ملخص البناء. لا يغيّر الفحص الإصدار المنشور.

```bash
sudo systemd-run --wait --pipe --collect -p User=isp -p WorkingDirectory="$PWD" -p EnvironmentFile=/etc/isp/server.env /usr/bin/node --input-type=module -e '
import {verifyApkIdentity} from "./src/apk-identity.js";
const [file,versionName,code]=process.argv.slice(1);
await verifyApkIdentity(file,{versionName,code:Number(code)},{
  apkSignerSha256:process.env.APK_SIGNER_SHA256,
  androidToolsDir:process.env.ANDROID_TOOLS_DIR || "/usr/bin"
});
console.log("APK OK")' /path/to/verified.apk VERSION_NAME VERSION_CODE
```


تحتاج الخدمة إعادة تشغيل ضمن نافذة التحديث اليدوي لقراءة الإعدادات. غياب الإعداد أو الأدوات يمنع رفع نسخة جديدة وإعادة تنشيط نسخة مؤرشفة. يستمر تنزيل الإصدار النشط. ينشر الرفع الناجح فوراً. إعادة تفعيل إصدار أقدم تغيّر رابط التنزيل ولا تخفض رقم الإصدار المثبت على أجهزة العملاء.

من المرحلة العاشرة تعرض لوحة المالك أعلى رقم إصدار مقبول، ولو حُذف الإصدار المؤرشف. لا يعاد استخدام الرقم بعد التراجع. عند استعادة لقطة قديمة قارن أيضاً بسجل الإصدارات الخارجية والملفات الموزّعة. تعيد واجهتا التنزيل وlatest.json التحقق من بصمة الملف؛ 503 تعني وجوب فحص المخزن دون تغيير الملف يدوياً. راجع [قائمة اعتماد الإصدار](release-readiness-ar.md).
