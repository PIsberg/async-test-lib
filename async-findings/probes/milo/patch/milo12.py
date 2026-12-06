# Rewrites a copy of the probe for the certificate API of Milo 1.2: python -I patch/milo12.py <copy>/src/main/java/com/example/Opc.java
import re, sys
p = sys.argv[1]
s = open(p, encoding='utf-8').read()
s, a = re.subn(r"        var factory = new RsaSha256CertificateFactory\(\) \{.*?new DefaultServerCertificateValidator\(trust, quarantine\)\);\n",
        "        var group = DefaultCertificateGroup.forIdentity(keys, new X509Certificate[] {certificate}, trust, quarantine,\n"
        "                new DefaultServerCertificateValidator(trust, quarantine));\n", s, flags=re.S)
s, b = re.subn(r"new DefaultCertificateManager\(quarantine, group\)", "new DefaultCertificateManager(group)", s)
assert a == 1 and b == 1, (a, b)
open(p, 'w', encoding='utf-8', newline='\n').write(s)
