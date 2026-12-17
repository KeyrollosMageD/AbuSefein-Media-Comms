#!/data/data/com.termux/files/usr/bin/bash
set -Eeuo pipefail
cd "$(dirname "$0")"

say(){ printf '\n%s\n' "$*"; }

if ! command -v java >/dev/null 2>&1; then
  say 'خطأ: Java غير مثبت. ثبّت JDK 17 من Termux: pkg install openjdk-17'
  exit 1
fi
if ! command -v gradle >/dev/null 2>&1 && [ ! -f ./gradlew ]; then
  say 'خطأ: Gradle غير موجود. ثبّته أولاً: pkg install gradle'
  exit 1
fi

JAVA_VER=$(java -version 2>&1 | sed -n '1s/.*version "\([0-9]*\).*/\1/p')
if [ -z "$JAVA_VER" ] || [ "$JAVA_VER" -lt 17 ]; then
  say "خطأ: المشروع يحتاج Java 17 أو أحدث. الإصدار الحالي: ${JAVA_VER:-غير معروف}"
  exit 1
fi

# The project targets Gradle 8.4, while some Termux installations expose an old
# system Gradle. Generate the missing wrapper with a minimal temporary settings
# file so old Gradle does not evaluate dependencyResolutionManagement().
if [ ! -f ./gradlew ] || [ ! -f ./gradle/wrapper/gradle-wrapper.jar ]; then
  if ! command -v gradle >/dev/null 2>&1; then
    say 'خطأ: ملفات Gradle Wrapper ناقصة ولا يوجد Gradle نظام لتوليدها.'
    exit 1
  fi
  say 'تجهيز Gradle Wrapper بالإصدار 8.4...'
  BACKUP=$(mktemp)
  TMPBUILD=$(mktemp)
  cp settings.gradle "$BACKUP"
  restore(){ cp "$BACKUP" settings.gradle; rm -f "$BACKUP" "$TMPBUILD"; }
  trap restore EXIT INT TERM
  printf "rootProject.name = 'AbuSefeinComms'\ninclude ':app'\n" > settings.gradle
  printf "" > "$TMPBUILD"
  gradle -b "$TMPBUILD" wrapper --gradle-version 8.4 --distribution-type bin
  restore
  trap - EXIT INT TERM
fi

chmod +x ./gradlew
say 'بناء نسخة Debug APK باستخدام Gradle 8.4...'
./gradlew --no-daemon assembleDebug
APK='app/build/outputs/apk/debug/app-debug.apk'
if [ -f "$APK" ]; then
  say "تم البناء بنجاح: $APK"
  ls -lh "$APK"
else
  say 'انتهى Gradle دون العثور على ملف APK في المسار المتوقع.'
  exit 1
fi
