# دليل طوارئ ARAM-TEK — خادم بديل معزول

هذه خطوات استعادة على مضيف جديد فقط. لا تستخدم المثبّت لتحديث خادم العملاء. أبقِ الخادم البديل معزولاً عن العملاء والشبكات الفعلية، واترك الخدمات متوقفة حتى تنتهي المراجعة. نفّذ الأوامر من جذر نسخة Git موثوقة ومطابقة لإصدار النسخة الاحتياطية ومزوّدة بأدوات هذه المرحلة.

## ما الذي نحفظه؟

عند تفعيله يشغّل isp-backup.timer خدمة نسخ SQLite عند 02:30 بالتوقيت المحلي للخادم ويعوّض التشغيل الفائت. العدد الافتراضي 14 ملفاً بالتسمية القياسية، وقد تغيّره قيمة BACKUP_KEEP في ملف البيئة. لا يغطي المؤقت الملفات الأخرى. تحقّق للقراءة فقط على الخادم الحالي:

```bash
systemctl is-enabled isp-backup.timer
systemctl list-timers --all isp-backup.timer
sudo journalctl -u isp-backup.service -n 20 --no-pager
```

حضّر لقطة متسقة وغير متصلة في مجلد خاص بصلاحية 700. راجع المسارات الفعلية محلياً دون نشر الأسرار. يجب أن تحتوي اللقطة بالمسارات النسبية التالية على:

- etc/isp/server.env بما فيه MASTER_KEY الأصلي وبيانات الإدارة، وetc/wireguard/wg-isp.conf.
- opt/isp/data/licence-signing.pem وملفات opt/isp/data/apk وopt/isp/data/router-backups. تقبل الأداة مجلدين فارغين، لذا قارن العدد والحجم بالمصدر.
- مجلد opt/isp/data/videos إذا رفعت فيديوهات تعليمية. تخزّن قاعدة البيانات العناوين فقط مع بيانات الملفات، وتحتاج المشاهدة إلى استعادة الملفات نفسها.
- opt/isp/backups مع نسخة حديثة مشفرة ومتحقق منها باسم server-YYYYMMDD-HHMMSS.db.enc بالتوقيت العالمي. لا تضع قاعدة حية أو ملفات WAL في اللقطة.

احفظ أيضاً معرّف إصدار Git ونسخة من الكود، وإعدادات Caddy والشهادات والجدار الناري وملفات تخصيص systemd وأي أسرار خارجية مثل FCM إن استُخدمت. لا يجمعها البرنامج تلقائياً. لا تستعد تخصيصات النظام آلياً. احتفظ بمفتاح GPG الخاص خارج الخادم والحزمة. انقل نسخة مشفرة إلى مخزن مستقل وسجّل بصمتها في سجل موثوق مستقل. البصمات الداخلية لا تثبت هوية المرسل.

```bash
# عيّن SNAPSHOT وBUNDLE وRECIPIENT_FPR إلى مسارات اللقطة والملف الجديد وبصمة المستلم
bash deploy/bundle-recovery.sh "${SNAPSHOT:?}" "${BUNDLE:?}" "${RECIPIENT_FPR:?}"
sha256sum "$BUNDLE"
```

## الاستعادة اليدوية

1. تحقّق من المصدر والبصمة الخارجية قبل فك التشفير. استخدم Ubuntu 24.04 مع Node 22 حديث في /usr/bin/node وPython 3 وGPG وwireguard-tools وiptables. خذ لقطة للمضيف البديل. استخدم مساحة مشفرة كافية للملفات المكشوفة. نفّذ كل خطوة على حدة وتوقف عند أي خطأ.

```bash
sudo bash deploy/install-clean.sh --new-host
work=$(mktemp -d "$HOME/aram-drill.XXXXXXXX")
bash deploy/restore-bundle.sh "${BUNDLE:?}" "$work/recovered"
root="$work/recovered"
```

2. راجع ملف البيئة محلياً قبل تثبيته. لا تنفذه بأمر source. تأكد من DB_PATH=/opt/isp/data/server.db ومسارات الترخيص وAPK ونسخ الراوترات القياسية. راجع أوامر WireGuard وأي إعدادات اتصال خارجي. توقف إذا كانت أي وجهة مستخدمة أو إذا كان اسم النسخة لا يطابق النمط القياسي. أوامر install تكتب فوق الملفات القائمة. اختر اسم ملف واحد من القائمة وعيّن المتغير BACKUP لاسمه فقط.

```bash
ls "$root/opt/isp/backups"
# توقّف إذا ظهر أي مسار من الأمر التالي
sudo find /etc/isp /etc/wireguard /opt/isp/data /opt/isp/backups -mindepth 1 ! -type d ! -name server.env.example -print
sudo install -m600 "$root/etc/isp/server.env" /etc/isp/server.env
sudo install -m600 "$root/etc/wireguard/wg-isp.conf" /etc/wireguard/wg-isp.conf
sudo install -o isp -g isp -m600 "$root/opt/isp/data/licence-signing.pem" /opt/isp/data/
sudo cp -a --no-clobber "$root/opt/isp/data/"{apk,router-backups} /opt/isp/data/
sudo chown -R isp:isp /opt/isp/data/{apk,router-backups}
if [ -d "$root/opt/isp/data/videos" ]; then
  sudo cp -a --no-clobber "$root/opt/isp/data/videos" /opt/isp/data/
  sudo chown -R isp:isp /opt/isp/data/videos
fi
sudo install -o isp -g isp -m600 "$root/opt/isp/backups/${BACKUP:?}" /opt/isp/backups/
```

3. مع توقف الخادم والمؤقت، نفّذ الاستعادة المحددة. ترفض الأداة ملف قاعدة موجوداً أو ملفات SQLite جانبية وتفحص المخطط والتكامل وكل ملفات APK ونسخ الراوترات المشار إليها قبل نشر القاعدة. إذا نقص ملف استعد الحزمة المطابقة أولاً؛ لا تُخفِ الخطأ بحذف فهرس البيانات.

```bash
sudo systemd-run --wait --pipe --collect -p User=isp -p Group=isp \
  -p WorkingDirectory=/opt/isp/server -p EnvironmentFile=/etc/isp/server.env \
  -p PrivateNetwork=yes -p NoNewPrivileges=yes \
  /usr/bin/node verify-backup.mjs /opt/isp/backups --restore-new "${BACKUP:?}"
```

4. افحص الأذونات ومطابقة مفاتيح الترخيص وWireGuard وملفات التطبيق وأعداد السجلات. اختبر /health داخل العزل. لا توجّه العملاء قبل اختبار عميل متوافق ونفق تجريبي ومراجعة DNS وTLS. امنع تشغيل خادمين بهوية النفق نفسها في الوقت ذاته. تفعيل الخدمات والمؤقت قرار يدوي منفصل.

## عند الفشل

لا تحذف قاعدة موجودة أو ملفاتها الجانبية. احتفظ بالمصدر المشفر والمفتاح والسجل المنقّح. أعد المضيف البديل إلى لقطته النظيفة عند فشل نسخ الإعدادات أو التشغيل. عالج السبب ثم اختر نسخة سليمة وأعد التجربة. رفض الكتابة يحمي قاعدة البيانات فقط، ونسخ ملفات النظام يدوياً لا يتراجع تلقائياً. لا ترجع إلى خادم أقدم بعد استقبال كتابات جديدة قبل تسويتها. أتلف مساحة العمل المؤقتة وفق سياسة التخزين بعد التحقق.

## النسخ الشامل الاختياري على خادم مجهّز

وحدتا aram-full مستقلتان عن مثبّت النظام وعن مؤقّت قاعدة البيانات. لا تفعّلهما قبل تجربة الاستعادة بمفتاح مستقل ومراجعة مساحة القرص وذاكرة /run وتهيئة تنبيه خارجي للفشل. توقيت المؤقّت المقترح 03:30 محلياً، والاحتفاظ الافتراضي سبع حزم محلية. يشغّل النظام المهمة الفائتة عند عودته. لا تغيّر إعداد النسخ الليلي.

تدعم المهمة حالة التثبيت القياسي فقط. راجع DB_PATH وLICENCE_KEY_PATH وAPK_DIR وROUTER_BACKUP_DIR في البيئة. ينبغي ضبطها صراحة إلى المسارات المطلقة المذكورة أعلاه. يلتقط البرنامج نسخة SQLite جديدة مشفرة ويتحقق من مخططها ويقارن بيانات وصفية لشجرة الملفات حول العملية. يُرفض تغيّر الملفات المكتشف. لا تضمن المقارنة معاملة ذرية بين SQLite والملفات، لذا تجنب تزامنها مع نشر الإصدارات والتعديلات الإدارية. لا تتضمن الحزمة الشفرة أو تاريخ النسخ السابقة أو إعدادات إضافية خارج المسارات المحددة.

للتجهيز اليدوي على مضيف اختبار جديد فقط، استخدم بصمة GPG من 40 خانة جرى تأكيدها خارج الخادم وملف مفتاح عام فقط. لا تنسخ المفتاح الخاص. نفذ من جذر المستودع وتوقف عند أي فشل. تحقق من خلو مسارات التثبيت التالية أولاً.

```bash
sudo install -d -m700 /var/lib/aram-full /etc/aram-full/gnupg /usr/local/lib/aram-full
sudo install -m700 deploy/{full-backup,bundle-recovery}.sh /usr/local/lib/aram-full/
sudo install -m644 deploy/aram-full.{service,timer} /etc/systemd/system/
sudo gpg --homedir /etc/aram-full/gnupg --batch --import "${PUBLIC_KEY_FILE:?}"
sudo gpg --homedir /etc/aram-full/gnupg --fingerprint
printf 'RECIPIENT_FPR=%s\nFULL_KEEP=7\n' "${RECIPIENT_FPR:?}" | sudo tee /etc/aram-full/settings >/dev/null
sudo systemctl daemon-reload
sudo systemctl start aram-full.service
sudo journalctl -u aram-full.service -n 30 --no-pager
```

كل مجلد مؤرخ بالتوقيت العالمي داخل /var/lib/aram-full يحوي recovery.gpg وSHA256SUMS. نفّذ sha256sum -c SHA256SUMS من داخله بعد النقل إلى جهاز الاستعادة ثم اختبر فك الحزمة والإجراءات أعلاه. المقارنة تكشف التلف ولا تثبت المصدر. لا يختبر خادم النسخ المفتاح الخاص. بعد اعتماد التجربة يمكن للمشغّل تفعيل الجدولة يدوياً بأمر sudo systemctl enable --now aram-full.timer وإيقاف الجدولة بأمر sudo systemctl disable --now aram-full.timer.

لنسخة إضافية، أضف FULL_MOUNT إلى ملف settings بقيمة مسار نقطة تركيب مستقلة ومحمية ومركّبة مسبقاً تدعم إعادة التسمية والمزامنة. تحقق من هوية وحدة التخزين قبل تفعيلها. لا ينشئ السكربت اتصالاً بخدمة سحابية. غياب نقطة التركيب أو امتلاؤها يفشّل المهمة بعد النشر المحلي ويوقف التدوير لتلك الدورة. راقب المساحة وأعد المحاولة بعد الإصلاح، وانقل الحزمة الفائتة يدوياً قبل التدوير إذا لزم حفظها. لا تُحذف النسخ الخارجية تلقائياً. عند انقطاع الطاقة أو القتل القسري افحص بقايا .stage و.partial بعد تأكيد توقف المهمة، فقد تحوي منطقة التجهيز المحلية أسراراً مكشوفة. استخدم قرصاً محلياً مشفراً.

## استعادة إضافات Ubuntu Desktop

بعد نجاح restore-lab على جهاز جديد، استخدم نسخة موثوقة واحدة من مجلد deploy تشمل migration.py وstage-migration.py وmigration-host.sh وlocal-backup.py وaram-health.py وrestore-desktop.sh. احتفظ بكلمات مرور الأرشيفات القديمة خارج الجهاز. لا تنقل مفتاح systemd القديم.

من حساب سطح المكتب شغّل الأمر التالي من مجلد الأدوات الموثوق. ينشئ بيانات اعتماد محلية جديدة ويتوقف عند وجود تثبيت سابق. لا تستخدمه كتحديث فوق خادم يعمل.

```bash
sudo bash restore-desktop.sh
```

يبقى المؤقتان متوقفين. بعد تشغيل الخادم وتهيئة الشبكة والتحقق من العنوان الصحيح، اختبر نسخة قاعدة البيانات ثم النسخة الكاملة. افحص الملفات في مجلد ARAM-TEK-Backups الخاص بالحساب الذي نفذ الأمر. راجع الأرشيفات القديمة قبل حذف أي شيء.

```bash
sudo systemctl start isp-backup.service &&
sudo systemctl start aram-local.service &&
sudo systemctl enable --now isp-backup.timer aram-local.timer &&
sudo systemctl start aram-health.service &&
sudo systemctl enable --now aram-health.timer
```

تستعيد الأداة سياسة إعادة تشغيل Caddy القياسية عند وجود ملفها السابق. راجع سياسة البطارية المحفوظة في مسار المعاينة قبل تطبيقها على جهاز مختلف. لا تنتقل إعدادات منع السكون أو حجز عنوان الشبكة أو أدوات التحقق من APK تلقائياً. راجع أيضاً docs/apk-publishing-ar.md.

على الخادم القائم يستخدم مؤقت النسخ المحلي نسخة خاصة من migration.py داخل /etc/aram-local. تحديث المستودع وحده لا يحدّثها. يجب تحديث هذه النسخة وملف local-backup.py المتوافق معها معاً ضمن الصيانة اليدوية، مع الحفاظ على owner وbackup.cred واختبار نسخة واستعادة منفصلة.

للمراجعة التي لا تثبّت قاعدة جديدة استخدم verify-backup.mjs /opt/isp/backups --verify-files بعد استعادة الملفات في المسارات المحددة. هذا يفحص البايتات دون تشغيل خادم أو توقيع تطبيق. راجع [التقرير النهائي](../docs/release-readiness-ar.md).
