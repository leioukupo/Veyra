#!/usr/bin/env python3
"""Regression test for the spoken-number rules in Speech.java.

The voice path turns written answers into something worth listening to ("12/17" -> 12月17日,
"-3~1℃" -> 零下3到1摄氏度, 3.5 -> 3点5). Those rules are regexes over Chinese text and are
trivially broken by an unrelated edit, so compile Speech.java and check the cases by hand.
"""
import os
import subprocess
import sys
import tempfile

CASES = [
    ("今天全天-3~1℃",            "今天全天零下3度到1度"),
    ("白天5℃，夜间-8℃",         "白天5度，夜间零下8度"),
    ("-8℃～-3℃",               "零下8度到零下3度"),
    ("降水概率60%，风力4-5级",   "降水概率百分之60，风力4到5级"),
    ("气温3.5度，降水5mm",        "气温3点5度，降水5毫米"),
    ("湿度85%，体感-7℃",         "湿度百分之85，体感零下7度"),
    ("12/17 有个会",             "12月17日 有个会"),
    ("13/9 不是日期",            "13/9 不是日期"),
    ("屏幕 16/9，照片 3/4",      "屏幕 16比9，照片 3比4"),
    ("内核 4.4.138",             "内核 4点4点138"),
    ("明天 10:30 出发",          "明天 10点30分 出发"),
    ("PM2.5 是 74",              "PM2点5 是 74"),
    ("风速 3.2m/s，能见度 12km", "风速 3点2米每秒，能见度 12公里"),
    ("便宜 2-3 元",              "便宜 2到3 元"),
    ("算式 5-3=2",               "算式 5-3=2"),
    ("内存 512MB，读 180MB/s",   "内存 512兆，读 180兆每秒"),
    ("零下-5℃",                  "零下5度"),
    ("2026-12-16 上线",          "2026年12月16日 上线"),
    # markdown bullets are not minus signs
    ("- 3 个方案，- 5 个风险",     "3 个方案，- 5 个风险"),
    ("方案 -3℃ 到 -1℃",          "方案 零下3度 到 零下1度"),
]

JAVA = '''
public class SpeechTest {
    public static void main(String[] a) {
        String[] pairs = System.getProperty("cases").split("\\u0001");
        for (String p : pairs) {
            String[] kv = p.split("\\u0002");
            System.out.println(kv[0] + "\\u0002" + com.veyra.pen.Speech.say(kv[0]) + "\\u0002" + kv[1]);
        }
    }
}
'''

def main():
    src = "app/src/com/veyra/pen/Speech.java"
    if not os.path.exists(src):
        print("speech-check: run from the repo root"); return 1
    with tempfile.TemporaryDirectory() as td:
        with open(os.path.join(td, "SpeechTest.java"), "w", encoding="utf-8") as f:
            f.write(JAVA)
        cp = [sys.executable]  # unused, kept for clarity
        r = subprocess.run(["javac", "-encoding", "UTF-8", "-d", td, src,
                            os.path.join(td, "SpeechTest.java")],
                           capture_output=True, text=True)
        if r.returncode:
            print(r.stderr); print("speech-check: compile failed"); return 1
        cases = "\u0001".join(i + "\u0002" + e for i, e in CASES)
        r = subprocess.run(["java", "-Dfile.encoding=UTF-8", "-cp", td,
                            "-Dcases=" + cases, "SpeechTest"],
                           capture_output=True, text=True)
        if r.returncode:
            print(r.stderr); print("speech-check: run failed"); return 1
        bad = 0
        for line in r.stdout.strip().split("\n"):
            got = line.split("\u0002")
            if len(got) != 3:
                continue
            src_t, out, want = got
            if out != want:
                bad += 1
                print("  MISMATCH  in:   %s\n            got:  %s\n            want: %s" % (src_t, out, want))
        if bad:
            print("speech-check FAILED: %d/%d" % (bad, len(CASES)))
            return 1
        print("speech-check: OK - %d spoken-number cases" % len(CASES))
        return 0

if __name__ == "__main__":
    sys.exit(main())
