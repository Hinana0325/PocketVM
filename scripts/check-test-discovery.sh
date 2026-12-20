#!/usr/bin/env bash
# 测试发现完整性门：单测类数与用例数只许涨不许跌。
# 防「测试被改名/误加 @Ignore/过滤写错导致整批不跑，CI 照样绿」。
# 基线在 scripts/test-baseline.txt（类数 用例数），涨了请显式更新基线提交。
set -euo pipefail
cd "$(dirname "$0")/.."

baseline_file="scripts/test-baseline.txt"
read -r base_classes base_tests < "$baseline_file"

# 源码侧：测试类文件数与 @Test 数
src_classes=$(find android/app/src/test -name '*Test.kt' | wc -l | tr -d ' ')
src_tests=$(grep -r --include='*Test.kt' -c '@Test' android/app/src/test | awk -F: '{s+=$2} END {print s+0}')

echo "源码测试类 $src_classes（基线 $base_classes），@Test $src_tests（基线 $base_tests）"
fail=0
if [ "$src_classes" -lt "$base_classes" ]; then
  echo "测试类数跌破基线：$src_classes < $base_classes" >&2; fail=1
fi
if [ "$src_tests" -lt "$base_tests" ]; then
  echo "@Test 数跌破基线：$src_tests < $base_tests" >&2; fail=1
fi

# 执行侧：Gradle 测试报告汇总（CI 单测后跑；本地没跑过则跳过这一段）
results_dir="android/app/build/test-results/testDebugUnitTest"
if [ -d "$results_dir" ]; then
  ran=$(grep -h -o 'tests="[0-9]*"' "$results_dir"/TEST-*.xml 2>/dev/null \
    | sed 's/tests="//; s/"//' | awk '{s+=$1} END {print s+0}')
  echo "实际执行用例 $ran"
  # assumeTrue 跳过的用例也计入 tests=，所以执行数应接近源码数；
  # 明显少于基线说明整批没被发现。
  if [ "$ran" -lt "$base_tests" ]; then
    echo "实际执行用例跌破基线：$ran < $base_tests" >&2; fail=1
  fi
else
  echo "无测试报告目录，跳过执行侧核对（本地未跑单测时正常）"
fi

exit "$fail"
