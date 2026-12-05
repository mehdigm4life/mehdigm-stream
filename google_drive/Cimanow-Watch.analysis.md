# تدقيق HAR الأصلي: Cimanow-Watch

- الملف: `google_drive/Cimanow-Watch.har` — HAR `1.2`، 1 صفحة و760 إدخالًا.
- بداية الصفحة المسجلة داخل HAR: `2026-12-05T01:04:44.794599Z` (كما وردت في الملف).
- تنبيه زمني: timestamp الالتقاط لاحق من تاريخ المراجعة المرجعي 2026-10-23؛ أُورد كما هو دون افتراض صحة ساعة الجهاز.
- فُكّت/قُرئت أجسام الاستجابات الـ760 كاملة؛ أخطاء فكّ الضغط: **0**.
- لم تُدرج قيم cookies أو الرموز أو معاملات query أو روابط الوسائط الموقعة في هذا التقرير.

## جرد الالتقاط كاملًا

- الطرق: `GET` 590; `POST` 148; `OPTIONS` 18; `CONNECT` 4
- الحالات: `-4` 5; `0` 12; `200` 583; `202` 8; `204` 77; `206` 6; `301` 1; `302` 27; `303` 3; `304` 15; `307` 1; `402` 1; `403` 6; `404` 15
- Content-Encoding: `identity` 471; `gzip` 215; `zstd` 74
- أجسام بقيت مضغوطة داخل HAR وفُكّت هنا: zstd 65; zstd-base64 9
- ملاحظة تمثيل: 9 أجسام صور zstd كانت Base64 نصيًا رغم غياب `content.encoding=base64`؛ كُشف الغلاف من magic bytes ثم فُكّ.
- أنواع المحتوى بعد الفحص: javascript 218; empty 185; binary 146; html 75; json 71; text 56; hls 9

ترتيب الأحداث أدناه زمني حسب `startedDateTime`، لا حسب موضع الإدخال في مصفوفة HAR.

## التسلسل الحقيقي: بوابة CimaNow ثم صفحة المشاهدة

- `01:00:57.712` HAR #728: `GET rm.freex2line.online/loadon/?link` → `200`، 1,607 بايت مفكوكة؛ تحويل داخل الصفحة إلى href.li/?redirect-target.
- `01:00:58.780` HAR #726: `GET href.li/?redirect-target` → `403`، 1,762 بايت مفكوكة.
- `01:01:01.690` HAR #723: `POST href.li/__challenge` → `200`، 0 بايت مفكوكة.
- `01:01:01.851` HAR #722: `GET href.li/?redirect-target` → `200`، 522 بايت مفكوكة؛ تحويل داخل الصفحة إلى rm.freex2line.online/redirectingfree/.
- `01:01:02.210` HAR #721: `GET rm.freex2line.online/redirectingfree/` → `200`، 1,578 بايت مفكوكة؛ تحويل داخل الصفحة إلى rm.freex2line.online/2020/02/blog-post.html.
- `01:01:02.696` HAR #720: `GET rm.freex2line.online/2020/02/blog-post.html/` → `200`، 1,193,566 بايت مفكوكة؛ HTML لصفحة blog-post مع سكربتات/بيانات بوابة كبيرة بعد فك Content-Encoding.
- `01:01:10.677` HAR #704: `GET rm.freex2line.online/2020/02/blog-post.html/` → `200`، 1,192,488 بايت مفكوكة؛ HTML لصفحة blog-post مع سكربتات/بيانات بوابة كبيرة بعد فك Content-Encoding.
- `01:01:22.584` HAR #624: `POST rm.freex2line.online/2020/02/blog-post.html/get-link.php?action` → `200`، 148 بايت مفكوكة؛ action=fbchallenge؛ POST fields=request_id,turnstile_cdata؛ response keys=blob, ok؛ claims keys=df,exp,iat,r (values hidden).
- `01:01:24.326` HAR #607: `POST rm.freex2line.online/2020/02/blog-post.html/get-link.php?action` → `200`، 199 بايت مفكوكة؛ action=fbverify؛ POST fields=blob,request_id,sol,solve_ms,turnstile_cdata,wd؛ response keys=ok, url؛ minted target=cimanow.cc/<item>/watching/?token.
- `01:01:28.648` HAR #590: `GET cimanow.cc/<item>/watching/?token` → `200`، 618,031 بايت مفكوكة؛ صفحة Vault من إصدار V15؛ marker V15A=نعم؛ حقل الحاوية 545,489 حرفًا؛ بيانات bootstrap الثنائية 69,812 حرفًا؛ stage-2 JS المفكوك 52,354 حرفًا؛ مؤشرات kx/XHR, AES fallback, V15 iframe decoder, relative _coreU.
- `01:01:30.049` HAR #573: `GET cimanow.cc/wp-content/themes/Cima%20Now%20New/core.php?action,f,n,t,token` → `200`، 195 بايت مفكوكة؛ action=kx؛ query keys=action,f,n,t,token؛ handshake JSON keys=exp, sh, sid, t.

الاستنتاج: التسلسل ليس قفزة مباشرة من `/loadon/` إلى `/watching/`. يوجد redirect داخل JavaScript، تحدّي `href.li` (محاولة 403 منفصلة ثم نجاح لاحق)، redirectingfree ثم blog-post؛ بعدها POST `fbchallenge` ثم `fbverify` إلى `get-link.php`. الاستجابة الثانية تعيد عنوان `/watching/?token=…` المطابق لطلب المشاهدة. لا تُعامل استجابة href.li ذات 403 على أنها تجاوز ناجح.

## فك صفحة المشاهدة وطلبات core.php

- `01:01:30.049` #573: action `kx`, status `200`, query keys `action,f,n,t,token`, JSON keys `exp, sh, sid, t`, iframe attrs `—`.
- `01:01:50.399` #496: action `switch`, status `200`, query keys `_chk,action,id,index,st,token`, JSON keys `—`, iframe attrs `data-v15`.
- `01:02:41.713` #473: action `switch`, status `200`, query keys `_chk,action,id,index,st,token`, JSON keys `—`, iframe attrs `data-v15`.
- `01:02:58.050` #433: action `switch`, status `200`, query keys `_chk,action,id,index,st,token`, JSON keys `—`, iframe attrs `data-v15`.
- `01:03:17.539` #368: action `switch`, status `200`, query keys `_chk,action,id,index,st,token`, JSON keys `—`, iframe attrs `data-v15`.
- `01:03:40.853` #256: action `switch`, status `200`, query keys `_chk,action,id,index,st,token`, JSON keys `—`, iframe attrs `data-v15`.
- `01:03:48.611` #216: action `switch`, status `200`, query keys `_chk,action,id,index,st,token`, JSON keys `—`, iframe attrs `data-v15`.
- `01:04:10.493` #132: action `switch`, status `200`, query keys `_chk,action,id,index,st,token`, JSON keys `—`, iframe attrs `data-v15`.

`action=kx` هو handshake السابق لفك AES-GCM في V15؛ جسمه JSON يحوي `sh`, `sid`, `t`, `exp`. استجابات `action=switch` السبع ترجع iframe بصفة `data-v15`، لا URL plaintext. يستعمل كود الصفحة المشغّل نفسه لفك الإطار، لذا يجب الحفاظ على سياق JavaScript/التوكن والـsession عند استخراج التبويبات.

## مسارات التشغيل والتنزيل التي ظهرت في كامل الالتقاط

- VK Video (`#245`): كائن الفيديو يعرض مفاتيح stream `dash_sep, failover_host, hls, hls_fmp4, mp4_1080, mp4_144, mp4_240, mp4_360, mp4_480, mp4_720` (تتضمن HLS/DASH حسب الرد)؛ لم تُطبع الروابط الموقعة.
- Byse (`#419`): `/api/videos/<code>/embed/details` JSON keys `cache_status, code, created_at, description, embed_frame_url, id, owner_private, poster_url, title`؛ سجل HAR أيضًا settings وطلبات تشغيل لاحقة.
- FileSunny (`#466`): `/api/stream?s=…` يعيد غلاف `data` بمفاتيح `ads_default, download, player_ui, poster, settings, slide, subtitles, title`؛ بعده سُجل master وvariant playlists وشرائح HLS.
- Forafile (`#480`): `/api/resolve?data=…` JSON يعيد 4 جودات: `1080p, 720p, 480p, 360p`؛ كل عنصر يحوي `name`, `url`, `filename` (قيم URL مخفية).
- Ok.ru (`#367`): `data-options → flashvars.metadata` يحوي 6 جودات (mobile, lowest, low, sd, hd, full) وحقول HLS/DASH/metadata؛ دليل واضح على مسار مباشر متعدد الجودة.
- HLS `s4.savefiles.com/hls2/01/00565/<opaque>/index-v1-a1.m3u8?e,i,s,sp,t,v` (`#48`, HTTP 200): 1,483 سطرًا، 0 تعريفات stream؛ hosts الشرائح s4.savefiles.com×738 .
- HLS `s4.savefiles.com/hls2/01/00565/<opaque>.urlset/master.m3u8?e,i,s,sp,t,v` (`#54`, HTTP 200): 4 سطرًا، 1 تعريفات stream؛ hosts الشرائح s4.savefiles.com×1 .
- HLS `strm4.uqload.vc/hls2/03/06402/<opaque>/index-v1-a1.m3u8?e,i,s,sp,t,v` (`#165`, HTTP 200): 2,955 سطرًا، 0 تعريفات stream؛ hosts الشرائح strm4.uqload.vc×1474 .
- HLS `strm4.uqload.vc/hls2/03/06402/<opaque>.urlset/master.m3u8?e,i,s,sp,t,v` (`#169`, HTTP 200): 10 سطرًا، 3 تعريفات stream؛ hosts الشرائح strm4.uqload.vc×3 .
- HLS `edge1-vienna-sprintcdn.owphbf24.com/hls2/09/12613/<opaque>/index-v1-a1.m3u8?asn,e,f,p,s,sp,srv,t` (`#381`, HTTP 200): 1,475 سطرًا، 0 تعريفات stream؛ hosts الشرائح edge1-vienna-sprintcdn.owphbf24.com×734 .
- HLS `edge1-vienna-sprintcdn.owphbf24.com/hls2/09/12613/<opaque>/master.m3u8?asn,e,f,p,s,sp,srv,t` (`#382`, HTTP 200): 4 سطرًا، 1 تعريفات stream؛ hosts الشرائح edge1-vienna-sprintcdn.owphbf24.com×1 .
- HLS `filesunny-play.com/e/<expiry>/<signature>/<video>/play-tt/<rendition>/a1.txt` (`#448`, HTTP 200): 1,850 سطرًا، 0 تعريفات stream؛ hosts الشرائح p19-ad-site-sign-sg.tiktokcdn.com×478, p16-ad-site-sign-sg.tiktokcdn.com×444 .
- HLS `filesunny-play.com/e/<expiry>/<signature>/<video>/play-tt/<rendition>/v540p.txt` (`#449`, HTTP 200): 1,850 سطرًا، 0 تعريفات stream؛ hosts الشرائح p16-ad-site-sign-sg.tiktokcdn.com×463, p19-ad-site-sign-sg.tiktokcdn.com×459 .
- HLS `filesunny-play.com/e/<expiry>/<signature>/<video>/play-tt/<rendition>/master.txt` (`#453`, HTTP 200): 7 سطرًا، 2 تعريفات stream؛ hosts الشرائح relative .
- محاولات MP4 بلا استجابة HTTP مسجلة: 6 (status 0؛ لا تثبت نجاح التشغيل ولا فشله).

الاستنتاج الاستخراجي: مسار Forafile موثّق كـresolver JSON لأربع جودات، وFileSunny وUqload يقدّمان قوائم HLS فعلية، بينما VK وOk.ru يقدّمان metadata/ملفات متعددة الجودة. طلبات worldcdn MP4 في هذا HAR حالتها `0`؛ لا يجوز اعتبارها تشغيلًا ناجحًا. روابط التوقيع والسلاسل الزمنية بقيت محجوبة.

## أثر التحليل على كود CimaNow

تُظهر صفحة V15 سلوكًا لا يظهر من فهرس الطلبات وحده: `atob()` يقرأ bytes ثنائية، ويُحمّل stage-2 عبر `Blob`/`URL.createObjectURL`، ثم يرسل XHR بعنوان `_coreU` نسبي إلى `core.php?action=kx` قبل كتابة HTML المفكوك. مسار Rhino السابق كان يعيد binary كـUTF-8، لا يحاكي Blob URL، ولا يجيب عن XHR؛ لذلك لا يصل إلى DOM قابل للاستخراج. عولجت هذه النقاط في `CimaNowCrypto`، وربط `CimaNowExtractors` طلب handshake بنفس HTTP session بعد حله على أصل صفحة المشاهدة، مع تقييده إلى المسار وحقول kx المتوقعة. أضيف اختبار fixture يشفّر bootstrap ببايتات أعلى من ASCII ويتحقق من Blob/XHR والـiframe المستخرج.

لم تُستخدم HAR نفسها كـfixture أو تضمينها في Git. الملف الأصلي يبقى محليًا في `google_drive/Cimanow-Watch.har`، والتقرير لا يحتوي قيم cookies أو tokens أو روابط موقعة.
