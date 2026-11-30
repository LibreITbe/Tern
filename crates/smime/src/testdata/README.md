Test fixtures made with OpenSSL 3 for a throwaway test CA ("Tern Test CA").
They are not secrets: the keys exist only for these tests (alice.p12 and
alice-legacy.p12 use the password "test-pw"; alice.pk8 is the same key unencrypted).

- ca.pem, alice.pem, bob.pem: CA and user certificates (emailProtection, 20 years)
- entity.txt: the MIME entity that was signed / encrypted
- signed-detached.p7s / signed-opaque.p7m: signed by bob (`openssl cms -sign`)
- enc-aes / enc-3des / enc-oaep / enc-ber (streamed, indefinite lengths): to alice
- enc-bob.p7m: to bob only (alice has no key for it)
