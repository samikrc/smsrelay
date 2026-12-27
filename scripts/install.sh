#!/bin/sh
export PATH="$HOME/Android/Sdk/platform-tools:$PATH"
# Find this out from the "Wireless Debugging" section in Developer options
adb pair 192.168.2.100:38515      # enter the pairing code when asked
adb connect 192.168.2.100:37535   # NOTE: the connect port differs from the pair port;
                                        # it is shown on the main Wireless debugging screen
adb install app/build/outputs/apk/debug/smsrelay-debug.apk
