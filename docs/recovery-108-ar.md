# تشغيل واستعادة ARAM-TEK على Ubuntu 24.04

هذه نسخة للمراجعة واختبار الاستعادة في جهاز افتراضي معزول. لا تشغّل install-clean.sh أو install.sh على الخادم العامل. الثاني لترحيل قديم. لا يتطلب دمج ملفات التوثيق تحديث Android أو إعادة تشغيل الخادم.

## نسخة الاختبار

من مستودع موثوق بعد اعتماد التغييرات، شغّل bash deploy/test-recovery.sh كمستخدم عادي. ينشئ مجلداً مؤقتاً من HEAD ويتحقق من إنشاء قاعدة تجريبية وتشفيرها واسترجاعها ورفض مفتاح خاطئ. لا يختبر بيانات العملاء أو اتصال الشبكة.

## خادم بديل

1. حضّر Ubuntu 24.04 مع systemd وGit وPython 3.12 وwireguard-tools وiptables وCaddy وNode.js 22.13 أو أحدث في /usr/bin/node. النسخة المرصودة 22.23.5. لا تعتمد على نسخة Node الافتراضية قبل التحقق. استخدم نسخة Git نظيفة يملكها root داخل الجهاز المعزول، بعد مراجعة الالتزام. تحقّق من عدم وجود خدمات أخرى تحمل أسماء المشروع وخذ لقطة للجهاز.
2. على الجهاز الجديد فقط نفّذ sudo bash deploy/install-clean.sh --new-host. يثبت الملفات وينشئ isp دون بدء الخدمات. إذا فشل بعد بدء النسخ فاستعد لقطة الجهاز. لا تحذف ملفات خدمة موجودة لتجاوز الفحص.
3. استعد server.env وfirebase.json في /etc/isp بصلاحيات root و0600 من خزنة آمنة. النموذج لا يتضمن القيم السرية. لا تستبدل MASTER_KEY أو مفتاح ترخيص المشروع. راجع HOST الفعلي. القيمة المحلية وحدها لا تكفي للوصول عبر WireGuard. تحقّق من منع الوصول العام المباشر إلى 8080 قبل تشغيل أي مستمع. انسخ deploy/70-aram-fcm.conf إلى /etc/systemd/system/isp-server.service.d/ بصلاحية 0600 عند تفعيل Firebase فقط.
4. استعد مفتاح الترخيص وملفات apk وrouter-backups في /opt/isp/data ونسخ server-*.db.enc في /opt/isp/backups بصلاحيات مقيدة للمستخدم isp. خذ نسخة خارجية مشفرة مستقلة عن الخادم. مؤقت قاعدة البيانات لا يحفظ هذه الملفات. احتفظ بمفاتيح توقيع Android وأسرار GitHub في خزنة مستقلة.
5. قبل تشغيل الخادم اختبر أحدث نسخة بالأمر التالي من جذر المشروع. يستخدم مجلداً مؤقتاً في /run. تأكد من وجود مساحة كافية وصلاحيات قراءة النسخ للمستخدم isp. لا يكتب فوق قاعدة البيانات العاملة. يتطلب الأمر أن يكون سكربت التحقق مثبتاً في /opt/isp/server/verify-backup.mjs بواسطة مُثبّت النسخة الجديدة.

```bash
sudo systemd-run --wait --pipe --collect -p User=isp -p Group=isp -p WorkingDirectory=/opt/isp/server -p EnvironmentFile=/etc/isp/server.env -p RuntimeDirectory=aram-restore-test -p RuntimeDirectoryMode=0700 -p PrivateNetwork=yes -p ProtectSystem=strict -p NoNewPrivileges=yes /usr/bin/node /opt/isp/server/verify-backup.mjs
```

6. على الجهاز البديل فقط مع توقف الخدمة وعدم وجود server.db أو ملفات WAL أو SHM، استعد الملف الذي اجتاز الفحص. استبدل NAME باسمه الفعلي. لا تستخدم هذا الأمر على النظام الأصلي.

```bash
sudo systemd-run --wait --pipe --collect -p User=isp -p Group=isp -p WorkingDirectory=/opt/isp/server -p EnvironmentFile=/etc/isp/server.env -p PrivateNetwork=yes /usr/bin/node src/backup.js restore /opt/isp/backups/NAME /opt/isp/data/server.db
```

7. استعد إعداد wg-isp الخاص في /etc/wireguard بصلاحية 0600. راجع هوية المفتاح و10.99.0.1/16 وUDP 51820 وip_forward وقواعد الجدار الناري وعزل العملاء. المتحكم يدير كل النظراء. لا تشغّل هويتين متطابقتين على الشبكة. استخدم مفاتيح اختبار في المختبر. راجع deploy/Caddyfile وDNS وNAT والشهادة قبل التحويل، ولا تستبدل إعدادات Caddy الحالية تلقائياً.
8. بعد عزل المختبر وإتمام إعداداته نفّذ systemctl daemon-reload بصلاحية الإدارة ثم شغّل wg-quick@wg-isp وaram-wg وisp-server بهذا الترتيب. افحص /health على 127.0.0.1 و10.99.0.1 والمنفذ 8080، واختبر عزل حسابين والنسخ والمزامنة وتطابق APK قبل تفعيل المؤقت والاتصال الخارجي. فعّل الخدمات للإقلاع بعد نجاح الاختبار. لا تحول DNS أو الحركة إلا بعد إيقاف الهوية القديمة وخطة رجوع تمنع اختلاف البيانات. عند الفشل اعزل البديل وأعد المرور للأصل بعد التحقق من عدم وجود كتابات جديدة.
