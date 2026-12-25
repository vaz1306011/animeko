#!/bin/sh
# 由 Xcode 的 "Build Kotlin Framework" 构建阶段调用, 编译当前平台的 AnimekoKit.framework.
set -e

# Xcode 不会读取 shell 配置, 因此在这里查找 Gradle 需要的 JDK 21.
if JDK=$(/usr/libexec/java_home -F -v 21 2>/dev/null); then
    export JAVA_HOME="$JDK"
elif [ -d /opt/homebrew/opt/openjdk@21 ]; then
    export JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
fi

cd "$SRCROOT/../../.."
exec ./gradlew -p app/tvos :framework:embedAndSignAppleFrameworkForXcode
