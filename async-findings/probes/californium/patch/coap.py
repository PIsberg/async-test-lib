# Candidate changes, for confirming the causes: (registration) the first response carries the notification number the
# resource had before the handler ran, and the relation is notified again if the resource changed since; (handler) a cancelled
# asynchronous request that is not an observe is reported to the handler as an error.
#   python -I patch/coap.py <directory with the extracted 3.14.0 sources>
import sys, pathlib
base = pathlib.Path(sys.argv[1]) / 'org/eclipse/californium/core'

def swap(name, old, new):
    p = base / name
    s = p.read_text(encoding='utf-8').replace('\r\n', '\n')
    assert s.count(old) == 1, (name, old, s.count(old))
    p.write_text(s.replace(old, new), encoding='utf-8', newline='\n')

swap('observe/ObserveRelation.java', """	private final ObservableResource resource;""", """	private final ObservableResource resource;
	private final int registeredAt;""")
swap('observe/ObserveRelation.java', """		this.resource = resource;
		this.exchange = exchange;""", """		this.resource = resource;
		this.registeredAt = resource.getNotificationSequenceNumber();
		this.exchange = exchange;""")
swap('observe/ObserveRelation.java', """				if (!response.isNotification()) {
					response.getOptions().setObserve(resource.getNotificationSequenceNumber());
				}
				return State.INIT;""", """				boolean changedSince = resource.getNotificationSequenceNumber() != registeredAt;
				if (!response.isNotification()) {
					response.getOptions().setObserve(registeredAt);
				}
				if (changedSince) {
					java.util.concurrent.CompletableFuture
							.runAsync(() -> ((org.eclipse.californium.core.server.resources.Resource) resource).handleRequest(exchange));
				}
				return State.INIT;""")
swap('CoapClient.java', """		protected void succeeded(final CoapResponse response) {""", """		@Override
		public void onCancel() {
			if (!(this instanceof ObserveMessageObserverImpl)) {
				failed();
			}
		}

		protected void succeeded(final CoapResponse response) {""")
