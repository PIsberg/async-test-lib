"""Sends CHANNEL_WINDOW_ADJUST from a consuming thread after releasing the ChannelInputStream lock.

Run with python -I on a directory holding the extracted sshj 0.41.2 sources.
"""
import pathlib, sys

p = pathlib.Path(sys.argv[1]) / 'net/schmizz/sshj/connection/channel/ChannelInputStream.java'
s = p.read_text(encoding='utf-8').replace('\r\n', '\n')

def swap(old, new):
    global s
    assert s.count(old) == 1, old
    s = s.replace(old, new)

swap('        lock.lock();\n        try {\n            while (buf.available() == 0) {', '        long adjustment = 0;\n        lock.lock();\n        try {\n            while (buf.available() == 0) {')
swap('            if (!chan.getAutoExpand()) {\n                checkWindow();\n            }\n        } finally {\n            lock.unlock();\n        }\n',
     '            if (!chan.getAutoExpand()) {\n                adjustment = Math.min(win.neededAdjustment(), buf.maxPossibleRemainingCapacity() - win.getSize());\n                if (adjustment > 0) {\n                    win.expand(adjustment);\n                }\n            }\n        } finally {\n            lock.unlock();\n        }\n'
     '        if (adjustment > 0) {\n            // May wait for a key exchange, which the transport reader can only finish if it can take the lock.\n            trans.write(new SSHPacket(Message.CHANNEL_WINDOW_ADJUST).putUInt32FromInt(chan.getRecipient()).putUInt32(adjustment));\n        }\n')
p.write_text(s, encoding='utf-8')
