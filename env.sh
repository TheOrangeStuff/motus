# source this: local toolchain on the arm64 build VM
export JAVA_HOME=$HOME/.local/opt/jdk17
export ANDROID_HOME=$HOME/android-sdk
export PATH=$JAVA_HOME/bin:$HOME/.local/opt/gradle-8.7/bin:$PATH
# Google's aapt2 is x86-64 only; pass the arm64 build on this host (CI doesn't need it)
gw() { ./gradlew -Pandroid.aapt2FromMavenOverride=$HOME/.local/opt/arm64-sdk-tools/build-tools/aapt2 "$@"; }
