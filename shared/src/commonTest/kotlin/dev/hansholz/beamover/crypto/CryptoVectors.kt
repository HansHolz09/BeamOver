package dev.hansholz.beamover.crypto

/**
 * Fixed vectors, the same as in the encryption specification for the Swift side. They come from an
 * independent implementation (Node's crypto module), not from the code under test. All values are hex
 * except the PeerInfo JSON and the code.
 */
internal object CryptoVectors {
    object Stream {
        const val KEY = "0ab7ec79275edc5c849458d5ddb9ed95fc02a662aaaaf636156475a238384aa5"
        const val CLIENT_RANDOM = "5b08b3b6a50562dad6cd51faa225f70e35e5b3fb9c911425b5471cfd035f2171"
        const val SERVER_RANDOM = "14d89eb49dae8733f5bf261617fc46a2ae9acc63930aaede6e76ded004c650c3"
        const val HELLO = "424f56311074cf79175e8edc6474fefe370f5b445b08b3b6a50562dad6cd51faa225f70e35e5b3fb9c911425b5471cfd035f2171"
        const val REPLY =
            "0114d89eb49dae8733f5bf261617fc46a2ae9acc63930aaede6e76ded004c650c33721031076c75f612dde3c447a320fcad6e52144ba476dbcfb1d76" +
            "7477d6ffcf"
        const val CONFIRMATION = "32e00bea5da10820fca1b5e55e16368750ecb6cdda224079f60141059b5717c7"
        const val CLIENT_DATA = "665837f72194c874201060ff14a4632a083b64a3d0895370e89d77dcba655e9b"
        const val SERVER_DATA = "f16db35927660ba14d8e28e5977b65c24699b5f862e217bb090b8e9f7ead2cce"
    }

    /** Two records of one direction. */
    object Records {
        const val KEY = "665837f72194c874201060ff14a4632a083b64a3d0895370e89d77dcba655e9b"
        val PLAIN = listOf("4265616d4f766572", "ff")
        const val FIRST = "0000001881c41a2465c73f6df48db926bd263a02d6b53af7f4768d74"
        const val SECOND = "00000011504c881616ca44f799427c0bb54ac10eca"
    }

    object Handshake {
        const val INITIATOR_STATIC = "483ac9dccb949b68b5403dc4e275aa970eb9d806dcbef2ffe4e48871d4ceecee"
        const val INITIATOR_STATIC_PUBLIC =
            "04b8b3c9847f48846181bba967fe357e0b27323539b85cf3a9cc036a76551b20f528a8e601e4b6207fb0c61de1ca8284d4e24008bf08c129c22ad026" +
            "407e63be41"
        const val INITIATOR_EPHEMERAL = "620be318ccfe9b1685ba2954a24c1b57f2cec0e57e5e2e0ae7c831e91d14309f"
        const val INITIATOR_EPHEMERAL_PUBLIC =
            "044c5ebded62f64441e06719e857e930b5d98872dc8c1b9533dfd4156a12e28ccd2668e86b1220b7e0d31132fcc1b58223465df8c275cf9402f5c799" +
            "77f5e7f96a"
        const val INITIATOR_NONCE = "fe62b3a47554a40e648fb0b2fe41b0aad4e5cb51a099627a954f8161fa38b4c8"
        const val INITIATOR_INFO = """{"id":"07acb0425cdb3c76de259688dd5f00a7","n":"MacBook","os":"ios"}"""
        const val RESPONDER_STATIC = "3b89c555c37e6ed93a5a7a6226b02a3a276fa974d6a963b0ccd654b04365d89a"
        const val RESPONDER_STATIC_PUBLIC =
            "040a3f5bc4700fd168c19659404aa6aff643cc63fa0ec5e2e1fd606781ee5cbd636c052b4f3aadf2d87e67b9e938fefb8159b63ba45431fd4578f972" +
            "bee8aa8da5"
        const val RESPONDER_EPHEMERAL = "4f59b20a2e70ef843c89814a5b15c851882fccafd2ffbde0f825b60d0f90f5ae"
        const val RESPONDER_EPHEMERAL_PUBLIC =
            "04c79777f29b97774c83436fd6a4d2594511351eaa5a90abb3f0bfae47c4d6f402d85c00430ba65d0988001660808c98dde117636f08171059d5e390" +
            "71d2fc4cd4"
        const val RESPONDER_NONCE = "12e1d7b3193961c23c4d34ea1d28f436199447f9f489f93e96f693090f95db47"
        const val RESPONDER_INFO = """{"id":"e456cbfacb081a2048501f8e4652f74b","n":"Pixel","os":"android"}"""
        const val MESSAGE_1 =
            "044c5ebded62f64441e06719e857e930b5d98872dc8c1b9533dfd4156a12e28ccd2668e86b1220b7e0d31132fcc1b58223465df8c275cf9402f5c799" +
            "77f5e7f96ab5c9f315e1e533666f1c857a8447a793723be4bde8e99de13990d3e0c43297cd"
        const val MESSAGE_2 =
            "04c79777f29b97774c83436fd6a4d2594511351eaa5a90abb3f0bfae47c4d6f402d85c00430ba65d0988001660808c98dde117636f08171059d5e390" +
            "71d2fc4cd46770c4734398de913bb58d9348d1de4859415e887afd1ef2b9a60c314e54dc6c73ee0af0d7b97b29d18e315583f415a21c6baf9eaae66e" +
            "5f8ca165974c2957abf656c781ec03bfb1cb5f4df1449c9ac5de392adf05965b91206492861ebfdcf37df79134a41ec3c6770cd95c71e9a36ab35278" +
            "e5468104c4c798c0d21ab6abc74d7d9a5b4881ef28c24b0243514a161312d96bdea98e5e8ced7de4a9b9aee9ad9de4ab7b010f4275edf1a7ed00171a" +
            "c4a9a2c23a07860d695b3851c6c9a5a6c5bec201d5a3"
        const val MESSAGE_3 =
            "7837e3ab16aac2388397d61caca13b8e81285254f2770187d1c6c626ebeec49b70b18398a3ccc09ec82dc14271e5bd83e3e2a8c5b1f3a62f0822bc67" +
            "dce78090f86c8cec550d1d5fecd83908f378118a2ca690d23d5018420dadc3d568379549e574deaaad8aa8a9ff7765f2ecbabdfad313a648492c2d0e" +
            "2bb8b20ec3f8a95a4d3e7b380756ea3499918484fd2510ad930b230520242ddd07817a671804aed92b3a00d509650c46c42e09647a192013dee8b868" +
            "8a93ea74961290ef0f4977fed1816a"
        const val CODE = "306162"
        const val INITIATOR_ACK = "001d0af859324e6a5ae0ca9b03125ae8825f2090ee75eab2dbc67decfc7677"
        const val RESPONDER_ACK = "001ddbf571906f761c431ecfa9e2950af744a3c613977172058590b5782715"
    }
}
