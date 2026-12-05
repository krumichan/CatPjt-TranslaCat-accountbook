# TranslaCat Accountbook

개인·공유 장부, 거래·환율, 분석과 영수증 OCR을 처리합니다. 장부·거래·작업 상태는 가계부 전용 DB에 저장합니다. Core는 세션, 계정과 알림을 연결합니다.

- 기술 스택 Java 21 · Spring Boot · MySQL

## 로컬 실행

```sh
./gradlew --no-daemon test bootJar
java -Duser.timezone=UTC -jar build/libs/translacat-accountbook-0.0.1-SNAPSHOT.jar
```

`src/main/resources/db/migration`을 전용 카탈로그에 적용하고 `ACCOUNTBOOK_DB_*`, `ACCOUNTBOOK_CORE_URL`, Core·AI 전용 자격을 설정합니다. `ACCOUNTBOOK_WRITE_ENABLED`의 기본값은 `false`입니다. 합성 환경에서 쓰기를 시험할 때만 명시적으로 활성화합니다. 개발·검증에는 합성 데이터와 전용 자격을 사용합니다.

## 검증 상태

맥미니에서 44개 집중 시험과 공개 404, 공유 장부 승계, 탈퇴 완료 ACK를 확인했습니다. 도쿄 운영 이전은 Linux amd64 12GB와 실제 공급자·저장소 검증을 통과한 뒤 진행합니다.

[TranslaCat 공통 문서](https://github.com/KrumiChan/CatPjt-TranslaCat-docs)
