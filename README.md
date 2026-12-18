# ArabicStream Extensions

مستودع إضافات CloudStream للمصادر العربية.

## الإضافات
| الإضافة | الموقع | الحالة |
|---|---|---|
| DonghuaArabic | https://www.donghuarabic.com/ | قيد التطوير |

## التوجه
- واجهة ومعلومات عربية قدر الإمكان.
- كل موقع في وحدة مستقلة، مع ملفات مشتركة عند الحاجة.
- المشاهدة فقط؛ لا توجد ميزة تنزيل ضمن هدف إضافة DonghuaArabic.
- عدم تثبيت روابط الفيديو المؤقتة أو رموز الجلسات داخل الكود؛ تُستخرج روابط التشغيل عند الطلب.

## بناء الإضافات
يتطلب البناء JDK 17 وAndroid SDK. بعد تجهيز Gradle Wrapper:
```bash
./gradlew make makePluginsJson
```
في Windows:
```powershell
.\gradlew.bat make makePluginsJson
```

ملفات `.cs3` و`plugins.json` الناتجة تُنشر في فرع `builds` بواسطة GitHub Actions.

## ملاحظات DonghuaArabic
تم توثيق مزودات تشغيل ظهرت في صفحات الحلقات: OK.ru (MPEG-DASH)، Odysee (HLS)، BitChute/Server0 (MP4 مباشر مع Range)، وRumble (HLS). ما زال دعم Dailymotion قيد الفحص، كما يلزم إكمال تحليل قائمة Rumble قبل اعتماد الجودة المتاحة.

لا تُعتبر هذه الملاحظات دليلاً على أن الإضافة اكتملت أو اختُبرت؛ البناء والاختبار سيُسجلان بعد تنفيذهما فعلياً.
