package com.personalagent.tool.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

/** 승인 미리보기 diff와 경고 (CLI check.test.js와 같은 사례). */
class TextDiffTest {

    static List<String> warn(String original, String oldStr, String newStr) {
        return TextDiff.editWarnings(original, original.indexOf(oldStr), oldStr, newStr);
    }

    @Test
    void 바뀐_부분만_문맥_3줄과_함께_새_파일은_dev_null_같으면_빈_문자열() {
        String before = "a\nb\nc\nd\ne\nf\ng\nh\n";
        assertThat(TextDiff.unified(before, before.replace("e\n", "E\n"), "x.txt"))
                .isEqualTo("--- a/x.txt\n+++ b/x.txt\n@@ -2,7 +2,7 @@\n b\n c\n d\n-e\n+E\n f\n g\n h\n");
        assertThat(TextDiff.unified(null, "a\nb\n", "n.txt"))
                .isEqualTo("--- /dev/null\n+++ b/n.txt\n@@ -0,0 +1,2 @@\n+a\n+b\n");
        assertThat(TextDiff.unified(before, before, "x.txt")).isEmpty();

        String far = IntStream.range(0, 20).mapToObj(i -> "l" + i).collect(Collectors.joining("\n")) + "\n";
        String changed = far.replace("l1\n", "L1\n").replace("l18\n", "L18\n");
        assertThat(TextDiff.unified(far, changed, "f").lines().filter(l -> l.startsWith("@@")).count()).isEqualTo(2);
    }

    @Test
    void old_str_바로_뒤_줄을_new_str에_다시_넣으면_중복_경고() {
        String py = "def f():\n    a = 1\n    b = 2\n    return a + b\n\nprint(f())\n";
        assertThat(warn(py, "    a = 1\n    b = 2", "    a = 1\n    b = 3\n    return a + b"))
                .singleElement().asString().contains("new_str 끝 1줄이 old_str 바로 뒤", "return a + b");
        assertThat(warn(py, "    b = 2\n", "    b = 5\n")).isEmpty();
        String imports = "import os\nimport sys\nprint(sys.argv)\n";
        assertThat(warn(imports, "print(sys.argv)\n", "import sys\nprint(sys.argv[1:])\n"))
                .singleElement().asString().contains("new_str 앞 1줄이 old_str 바로 앞");
        assertThat(warn("if (a) {\n  x();\n}\n", "  x();", "  x(1);\n}")).isEmpty();
    }

    @Test
    void 다른_이름의_줄로_바뀌어_사라지는_줄_끼워_넣기를_바꾸기로_처리() {
        // docs/feedback/10 4.3: chat 139 — "이 줄 바로 아래에 넣으라"를 loadFile 줄을 지우고 그 자리에 넣음
        String main = "function createWindow() {\n  mainWindow.loadFile(INDEX);\n}\n";
        assertThat(warn(main, "  mainWindow.loadFile(INDEX);", "  if (process.env.EMMA_SMOKE) {\n"
                + "    mainWindow.webContents.once('did-finish-load', () => console.log('SMOKE_OK'));\n  }"))
                .containsExactly("old_str에 있던 줄 1개가 new_str에서 빠져 지워집니다: `mainWindow.loadFile(INDEX);`");
        // chat 143: preload의 openFolder 자리에 새 항목들을 씀
        String preload = "contextBridge.exposeInMainWorld('emma', {\n  openFolder: () => ipcRenderer.invoke('open-folder'),\n});\n";
        assertThat(warn(preload, "  openFolder: () => ipcRenderer.invoke('open-folder'),",
                "  sendText: (text) => ipcRenderer.invoke('send', text),\n  onReply: (cb) => ipcRenderer.on('reply', cb),"))
                .containsExactly("old_str에 있던 줄 1개가 new_str에서 빠져 지워집니다: `openFolder: () => ipcRenderer.invoke('open-folder'),`");
        // chat 143: 핸들러를 다른 핸들러로 바꿈 → 이름이 같은 줄(ipcMain.handle, return)은 고친 줄, 대화 상자를 여는 줄은 사라짐
        String handlers = "ipcMain.handle('open-folder', async () => {\n  const r = await dialog.showOpenDialog(win);\n"
                + "  return r.filePaths[0];\n});\n";
        assertThat(warn(handlers, handlers.substring(0, handlers.length() - 1),
                "ipcMain.handle('send', async (_e, text) => {\n  return controller.send(text);\n});"))
                .containsExactly("old_str에 있던 줄 1개가 new_str에서 빠져 지워집니다: `const r = await dialog.showOpenDialog(win);`");

        // 한 줄을 한 줄로 바꾼 것은 흔한 정상 수정과 모양이 같아 알리지 않음
        assertThat(warn(preload, "  openFolder: () => ipcRenderer.invoke('open-folder'),",
                "  sendText: (text) => ipcRenderer.invoke('send', text),")).isEmpty();
        assertThat(warn("a.txt\ntwo\n", "two", "three")).isEmpty();
        // 같은 이름의 줄로 고친 것, 옮긴 줄은 지워지는 줄이 아님
        assertThat(warn("let a = 1;\nlet b = 2;\n", "let a = 1;\nlet b = 2;", "let a = 10;\nlet b = 20;\nlet c = 30;"))
                .isEmpty();
        assertThat(warn("a();\nb();\n", "a();\nb();", "b();\na();")).isEmpty();
    }

    @Test
    void 끼워_넣기_경고는_넣는_자리_앞뒤의_줄과_비교() {
        // insert_after의 기준 줄을 new_str에 다시 쓰면 중복 (oldStr ""·first는 넣는 자리)
        String preload = "expose({\n  openFolder: () => invoke('open-folder'),\n});\n";
        int pos = preload.indexOf("});");
        assertThat(TextDiff.editWarnings(preload, pos, "",
                "  openFolder: () => invoke('open-folder'),\n  sendText: (t) => invoke('send', t),\n"))
                .containsExactly("new_str 앞 1줄이 넣는 자리 바로 앞의 기존 줄과 같아, 적용하면 중복됩니다: "
                        + "`openFolder: () => invoke('open-folder'),`");
        // insert_before의 기준 줄을 new_str 끝에 다시 쓰면 중복
        assertThat(TextDiff.editWarnings(preload, preload.indexOf("  openFolder"), "",
                "  sendText: (t) => invoke('send', t),\n  openFolder: () => invoke('open-folder'),\n"))
                .containsExactly("new_str 끝 1줄이 넣는 자리 바로 뒤의 기존 줄과 같아, 적용하면 중복됩니다: "
                        + "`openFolder: () => invoke('open-folder'),`");
        assertThat(TextDiff.editWarnings(preload, pos, "", "  sendText: (t) => invoke('send', t),\n")).isEmpty();
    }

    @Test
    void 지워지는_기존_줄_들여쓰기만_바뀐_줄_자리표시자() {
        String struct = "Struct Data\n  int A\n  bool HasScale\n  float Scale\nEndStruct\n";
        assertThat(warn(struct, "  int A\n  bool HasScale\n  float Scale\n", "  int A\n  float Scale\n  int B\n"))
                .containsExactly("old_str에 있던 줄 1개가 new_str에서 빠져 지워집니다: `bool HasScale`");
        assertThat(warn("; comment\nint y\n", "; comment\nint y", "\t; comment\nint y = 0"))
                .containsExactly("들여쓰기만 바뀐 줄 1개: `; comment`");
        String papyrus = "Function ApplyBody()\n  int x = 1\n  Foo(x)\nEndFunction\n";
        assertThat(warn(papyrus, "  int x = 1\n  Foo(x)\n", "  int x = 2\n  ; ... (rest of the function)\n"))
                .containsExactly("old_str에 있던 줄 1개가 new_str에서 빠져 지워집니다: `Foo(x)`",
                        "자리표시자로 보이는 줄이 있습니다(실제 코드가 지워질 수 있음): `; ... (rest of the function)`");
        assertThat(warn("const a = {\n  b: 1,\n};\n", "  b: 1,", "  b: 1,\n  ...rest,")).isEmpty();
        assertThat(warn(struct, "  bool HasScale\n", "")).isEmpty();
    }

    @Test
    void file_write_경고_덮어쓰기_줄바꿈_없는_파일에_이어_쓰기() {
        assertThat(TextDiff.writeWarnings(null, "a\n", false)).isEmpty();
        assertThat(TextDiff.writeWarnings("one\ntwo\n", "three\n", false)).singleElement().asString()
                .contains("통째로 덮어씁니다");
        assertThat(TextDiff.writeWarnings("one\ntwo\n", "three\n", true)).isEmpty();
        assertThat(TextDiff.writeWarnings("no newline", "x", true)).singleElement().asString()
                .contains("줄바꿈으로 끝나지 않아");
    }
}
