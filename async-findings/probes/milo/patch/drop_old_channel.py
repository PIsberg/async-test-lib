# Candidate fix, for confirming the cause: when ActivateSession moves a Session to a new SecureChannel, answer the Publish
# requests still queued from the old one instead of keeping them in front of the new ones.
#   python -I patch/drop_old_channel.py <directory with the extracted 1.1.8 sources of sdk-server>
import sys, pathlib
root = pathlib.Path(sys.argv[1]) / 'org/eclipse/milo/opcua/sdk/server'

def replace(path, old, new):
    s = path.read_text(encoding='utf-8').replace('\r\n', '\n')
    assert s.count(old) == 1, (path, old)
    # the released jar carries Guava relocated
    s = s.replace(old, new).replace('import com.google.common.', 'import org.eclipse.milo.shaded.com.google.common.')
    path.write_text(s, encoding='utf-8', newline='\n')

replace(root / 'subscriptions/PublishQueue.java', '  public synchronized boolean isEmpty() {',
        '  public synchronized void discardRequests() {\n'
        '    PendingPublish pending;\n'
        '    while ((pending = pendingQueue.poll()) != null) {\n'
        '      pending.responseFuture.completeExceptionally(new UaException(StatusCodes.Bad_SecureChannelClosed));\n'
        '    }\n'
        '  }\n\n'
        '  public synchronized boolean isEmpty() {')
replace(root / 'SessionManager.java', '            session.setSecureChannelId(secureChannelId);\n',
        '            session.setSecureChannelId(secureChannelId);\n'
        '            session.getSubscriptionManager().getPublishQueue().discardRequests();\n')
