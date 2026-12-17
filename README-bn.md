# TapPilot 1.0.0 — সেটআপ গাইড (বাংলা)

TapPilot দিয়ে Claude বা অন্য AI আপনার ফোন দেখতে ও চালাতে পারে, শুধু আপনি অনুমতি দিলে।
দুটো অংশ: (১) আপনার VPS-এ একটা ছোট সার্ভার (relay), (২) ফোনে TapPilot অ্যাপ।

---

## ধাপ ১ — একটা ঠিকানা (subdomain) ঠিক করুন
যেমন: `relay.আপনার-ডোমেইন.com`। এই নাম পরে সব জায়গায় লাগবে।
DNS-এ এই নামটা VPS-এর IP-তে দিতে হবে (A record)। এটা আপনার হ্যাঁ ছাড়া কেউ করবে না।

## ধাপ ২ — VPS-এ relay বসানো
ZIP-এর সব ফাইল VPS-এ একটা ফোল্ডারে রেখে, root হিসেবে চালাতে হয়:

```
RELAY_DOMAIN=relay.আপনার-ডোমেইন.com bash install.sh
```

এটা নিজে নিজে যা করে:
- আগে **backup** নেয় (`/var/backups/tappilot/`)
- শুধু নিজের ফোল্ডার `/opt/tappilot-relay` আর নিজের পোর্ট 8792 ব্যবহার করে
- নিজের nginx ফাইল বানায়, `nginx -t` পাস না করলে নিজেরটা সরিয়ে দেয়
- অন্য কোনো সাইট (pixfern সহ) ছোঁয় না
- শেষে একটা **৬ সংখ্যার setup code** দেখায় (১০ মিনিট চলে)

তারপর HTTPS চালু: `certbot --nginx -d relay.আপনার-ডোমেইন.com`

টার্মিনাল না চালাতে চাইলে: আমাকে "হ্যাঁ, VPS-এ বসাও" বললে আমি করে দেব (আগে backup)।
পরে নতুন setup code লাগলে: `sudo -u tappilot /opt/tappilot-relay/venv/bin/python /opt/tappilot-relay/app/cli.py phone-code`

## ধাপ ৩ — ফোনে অ্যাপ
1. APK লিংক থেকে নামান, ইনস্টল করুন।
2. অ্যাপ খুলুন → relay ঠিকানা (`https://relay....`) আর setup code লিখে **Pair** চাপুন।
3. Home-এ "Finish setup" কার্ডে তিনটে জিনিস চালু করুন:
   - **Accessibility service** → TapPilot চালু
     (ধূসর হয়ে থাকলে: App info → ⋮ → Allow restricted settings, তারপর আবার)
   - **Notifications** → Allow
   - **Battery: unrestricted** → Allow

## ধাপ ৪ — Claude-এ যোগ করা
1. অ্যাপে **Connect** ট্যাব → ঠিকানাটা Copy করুন (`https://relay..../mcp`)।
2. Claude → Settings → Connectors → **Add custom connector** → ঠিকানা দিন।
3. Claude সাইন-ইন পেজ খুলবে, কোড চাইবে → অ্যাপে **Get sign-in code** চেপে ৬ সংখ্যা দিন।
4. ফোনে popup আসবে → নাম দেখে **Allow**।

যে অ্যাপ সাইন-ইন পারে না: Connect → "Create an access key" → সেই key header হিসেবে দিন।

## ব্যবহার
- **Off** — AI কিছুই দেখে না, করে না (ফোন restart হলে সবসময় Off)
- **View only** — শুধু স্ক্রিন দেখে
- **Control on** — ট্যাপ/টাইপ করতে পারে; জরুরি কাজে (পাঠানো, মোছা, কেনা, সেটিংস) প্রতিবার popup, ৪৫ সেকেন্ডে উত্তর না দিলে নিজে থেকে "না"
- বন্ধ করার ৩ উপায়: অ্যাপে **Stop now**, notification-এ **Stop**, উপরের ছোট বারে ট্যাপ
- নির্দিষ্ট সময় পর নিজে Off হয় (Settings-এ 15/30/60 মিনিট)
- bKash, Nagad, ব্যাংক অ্যাপ AI কখনো দেখবে না (Settings-এ তালিকা বদলানো যায়)
- password/PIN/OTP ঘর লুকানো, টাইপ করা যায় না
- কোন AI কী করেছে: **Activity** ট্যাব (শুধু ফোনেই থাকে)

## জানা সীমা (1.0.0)
- APK টা debug build: নতুন version বসাতে আগেরটা uninstall করতে হতে পারে।
- "জরুরি কাজ" চেনা ১০০% নয়; তাই নতুন কিছুতে Control বেশিক্ষণ খোলা রাখবেন না।
- ব্যাংক বা secure অ্যাপের স্ক্রিনশট কালো আসে (এটা Android-এর নিয়ম)।
