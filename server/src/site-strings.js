/**
 * Short interface texts of the public website, in Arabic and English.
 * Long pages (landing, pricing, about, contact, privacy, terms, refund) live as one HTML file per language
 * in web-ui/pages/. Keep both languages complete: the tests compare the two key sets.
 *
 * Used in templates as {{t:key}} (escaped) or {{h:key}} (raw HTML; only for strings written here).
 */
export const STRINGS = {
  ar: {
    'nav.videos': 'فيديوهات تعليمية',
    'page.videos.title': 'فيديوهات تعليمية — ARAM-TEK',
    'page.videos.desc': 'شاهد خطوات استخدام تطبيق ARAM-TEK من داخل التطبيق.',
    'videos.empty': 'لم تُنشر فيديوهات بعد. يمكنك الآن تصفّح الدليل المكتوب.',
    'videos.list': 'قائمة الفيديوهات',
    'videos.open': 'فتح الفيديو في نافذة مستقلة',
    'nav.features':'ميزات التطبيق','page.features.title':'ميزات التطبيق — ARAM-TEK','page.features.desc':'اكتشف أدوات إدارة راوترات MikroTik والمشتركين والهوتسبوت والتحصيل والمراقبة من هاتفك.',
    'nav.guide':'دليل التطبيق','page.guide.title':'دليل استخدام ARAM-TEK','page.guide.desc':'من تثبيت تطبيق أندرويد وربط MikroTik إلى إدارة المشتركين والتراخيص وحل الأعطال.',
    'nav.label': 'التنقل الرئيسي',
    'nav.pricing': 'الأسعار',
    'nav.about': 'من نحن',
    'nav.contact': 'اتصل بنا',
    'foot.label': 'روابط قانونية',
    'foot.privacy': 'سياسة الخصوصية',
    'foot.terms': 'شروط الاستخدام',
    'foot.refund': 'سياسة الاسترداد',
    'lang.name': 'English',
    'lang.code': 'en',
    'lang.title': 'Switch to English',

    'page.landing.title': 'ARAM-TEK — إدارة شبكات الإنترنت',
    'page.landing.desc': 'ARAM-TEK لإدارة مشتركي شبكات الإنترنت وراوترات MikroTik من تطبيق أندرويد.',
    'page.pricing.title': 'الأسعار — ARAM-TEK',
    'page.pricing.desc': 'باقات ترخيص ARAM-TEK: ترخيص واحد لكل راوتر، وتجربة مجانية قبل الدفع.',
    'page.about.title': 'من نحن — ARAM-TEK',
    'page.about.desc': 'تعرّف على ARAM-TEK: أداة لأصحاب شبكات الإنترنت لإدارة راوترات MikroTik ومشتركيهم.',
    'page.contact.title': 'اتصل بنا — ARAM-TEK',
    'page.contact.desc': 'طرق التواصل مع ARAM-TEK لتفعيل الحساب والتجديد والدعم.',
    'page.privacy.title': 'سياسة الخصوصية — ARAM-TEK',
    'page.privacy.desc': 'ما البيانات التي تجمعها ARAM-TEK، ولماذا، وكيف تُحمى.',
    'page.terms.title': 'شروط الاستخدام — ARAM-TEK',
    'page.terms.desc': 'شروط استخدام خدمة ARAM-TEK.',
    'page.refund.title': 'سياسة الاسترداد — ARAM-TEK',
    'page.refund.desc': 'متى وكيف يمكن استرداد دفعة اشتراك ARAM-TEK.',

    'apk.download': 'تحميل تطبيق ARAM-TEK',
    'apk.soon': 'تحميل التطبيق قريباً',
    'apk.version': 'الإصدار',
    'wa.chat': 'تواصل معنا عبر واتساب',
    'wa.open': 'فتح واتساب',



  },

  en: {
    'nav.videos': 'Video tutorials',
    'page.videos.title': 'Video tutorials — ARAM-TEK',
    'page.videos.desc': 'Learn how to use ARAM-TEK with step-by-step recordings of the app.',
    'videos.empty': 'No videos have been published yet. In the meantime, explore the written guide.',
    'videos.list': 'All tutorials',
    'videos.open': 'Open video in a new tab',
    'nav.features':'App features','page.features.title':'App features — ARAM-TEK','page.features.desc':'Explore MikroTik management, subscriber billing, hotspot tools and monitoring on Android.',
    'nav.guide':'User guide','page.guide.title':'ARAM-TEK Android guide','page.guide.desc':'Connect MikroTik routers and manage subscribers, cards, backups and licences from Android.',
    'nav.label': 'Main navigation',
    'nav.pricing': 'Pricing',
    'nav.about': 'About',
    'nav.contact': 'Contact',
    'foot.label': 'Legal',
    'foot.privacy': 'Privacy policy',
    'foot.terms': 'Terms of use',
    'foot.refund': 'Refund policy',
    'lang.name': 'العربية',
    'lang.code': 'ar',
    'lang.title': 'التبديل إلى العربية',

    'page.landing.title': 'ARAM-TEK — Internet network management',
    'page.landing.desc': 'ARAM-TEK manages the subscribers of your internet network and your MikroTik routers from your Android phone.',
    'page.pricing.title': 'Pricing — ARAM-TEK',
    'page.pricing.desc': 'ARAM-TEK licence plans: one licence per router, with a free trial before you pay.',
    'page.about.title': 'About — ARAM-TEK',
    'page.about.desc': 'About ARAM-TEK: a tool for internet-network owners to manage their MikroTik routers and subscribers.',
    'page.contact.title': 'Contact — ARAM-TEK',
    'page.contact.desc': 'How to reach ARAM-TEK for account activation, renewals and support.',
    'page.privacy.title': 'Privacy policy — ARAM-TEK',
    'page.privacy.desc': 'What data ARAM-TEK collects, why, and how it is protected.',
    'page.terms.title': 'Terms of use — ARAM-TEK',
    'page.terms.desc': 'Terms for using the ARAM-TEK service.',
    'page.refund.title': 'Refund policy — ARAM-TEK',
    'page.refund.desc': 'When and how a subscription payment to ARAM-TEK can be refunded.',

    'apk.download': 'Download the ARAM-TEK app',
    'apk.soon': 'App download coming soon',
    'apk.version': 'Version',
    'wa.chat': 'Chat with us on WhatsApp',
    'wa.open': 'Open WhatsApp',



  },
};
