# Upstream components · 원본 구성 요소

[Genymobile gnirehtet v2.5.1](https://github.com/Genymobile/gnirehtet/tree/67e1fafcc2cb8bbe0f04606ddb2b108dee9bebb6)
Copyright (C) 2017 Genymobile · [Apache-2.0](LICENSE.gnirehtet)

[릴레이 빌드 스크립트](../scripts/build_relay.sh)는 위 커밋의 Rust 릴레이와 Cargo.lock을 그대로 사용합니다. ZIP에는 원본 라이선스와 Rust 의존성 고지 파일 `arm64/NOTICE.txt`가 들어 있습니다. 두 기기에는 WGNI Aware APK를 설치합니다.

[The relay build script](../scripts/build_relay.sh) uses the pinned Rust relay and Cargo.lock without changes. The ZIP includes the upstream license and dependency notices in `arm64/NOTICE.txt`. Both devices use the WGNI Aware APK.

[AlphaBs/termux-gnirehtet](https://github.com/AlphaBs/termux-gnirehtet)의 Termux 실행 구조를 참고했습니다. 해당 프로젝트의 코드나 바이너리는 포함하지 않습니다.

[AlphaBs/termux-gnirehtet](https://github.com/AlphaBs/termux-gnirehtet) informed the Termux setup. No code or binaries from that project are distributed here.
