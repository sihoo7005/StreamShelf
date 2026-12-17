# StreamShelf

[StreamShelf 저장소](https://github.com/sihoo7005/StreamShelf)의 루트 폴더가 Android 프로젝트입니다.

Java 17, Gradle 8.13, Android SDK 36, NDK 28.2.13676358을 준비하세요.
저장소 루트에서 다음 명령으로 단위 테스트와 디버그 빌드를 실행할 수 있습니다.

```sh
gradle :app:testDebugUnitTest :app:assembleDebug
```

APK는 `app/build/outputs/apk/debug/app-debug.apk`에 생성됩니다.
단위 테스트는 `app/src/test/`, 기기 테스트는 `app/src/androidTest/`에 있습니다.
