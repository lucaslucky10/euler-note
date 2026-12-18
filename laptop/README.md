# 오일러 노트 (노트북)

태블릿 앱 오일러 노트의 윈도우 쪽입니다. 설치와 태블릿 연결은 저장소 맨 위 README를 보세요.

## 세 부분

- `app\` 창 프로그램. `EulerNote.cs`를 `build.ps1`(`설치.cmd`가 부름)이 Windows에 들어 있는 C# 컴파일러로 만들고, 화면은 WebView2로 `web\app`을 보여 줍니다. 처음 만들 때 WebView2 SDK를 nuget.org에서 한 번 받습니다.
- `host\` 창 뒤에서 도는 Python 프로그램(127.0.0.1:8765). 서재, 태블릿과 맞추기, 원본 PDF에 필기 입히기, 모의고사, HWP 변환을 맡습니다. 어떤 Python으로 켤지는 `app\python.txt`에 적혀 있습니다.
- `web\app\` 창 안의 화면(서재, PDF 보기와 필기, 설정).

## 켜지고 꺼지는 때

- 바로 가기로 창을 열면 host가 같이 켜지고, 창을 닫으면 잠시 뒤 꺼집니다. 설정의 "창을 닫아도 동기화 계속하기"를 켜면 창을 닫아도 남습니다.
- 원본 PDF에 필기를 입히는 일은 host가 켜져 있는 동안만 합니다. 설정의 "필기를 원본 PDF에도 입히기"를 끄면 원본 PDF가 필기 없는 원래 모습으로 돌아갑니다(필기는 `.sidetab` 폴더에 그대로 있습니다).

## 연결 키와 보안

- 연결 키는 처음 켤 때 이 노트북에서 만들어져 `config.json`에 저장됩니다. 이 노트북 밖에서 오는 요청은 화면 파일까지 전부 키가 있어야 합니다.
- "같은 Wi-Fi로 태블릿 연결"이 꺼져 있으면 다른 기기에서 오는 요청은 모두 거절합니다. 켜면 같은 포트를 네트워크에도 엽니다. 이 연결은 암호화되지 않으므로 집처럼 믿을 수 있는 Wi-Fi에서만 켜세요.
- `config.json`의 `"tailscale": false`는 Tailscale을 쓰지 않게 합니다.

## 파일

- `host\main.py` 시작, 연결 키 확인, Wi-Fi 연결 · `desk.py` 서재와 동기화 · `sync.py` 태블릿과 같은 이름으로 문서 부르기
- `pdfstore.py` PDF와 필기 저장 · `inkfile.py` 원본 PDF에 필기 입히기 · `pages.py` 쪽 그림
- `mock.py`, `exam.py`, `exam_engine.py` 모의고사 · `matte.py` 그림 배경 지우기 · `hwpconv.py`, `hwp2pdf.ps1` HWP(이 노트북에 한글이 있을 때)
- `adbctl.py` USB 케이블(adb) · `viewers.py`, `winutil.py` 윈도우 도우미 · `tools_api.py` 창의 작은 요청들
