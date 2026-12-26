package dev.dheeraj.pocket.download.engine

import java.util.Base64
import java.util.zip.GZIPInputStream

/** One second of FFmpeg's own test picture (64x64) and a 440 Hz tone, gzipped. Nothing here was recorded or downloaded. */
internal object SampleMedia {
    /** H.264 and AAC in one transport stream, with several AAC frames to a packet, as HLS sends them. */
    val both: ByteArray by lazy {
        unpack(
            """
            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
            """,
        )
    }

    /** H.264 with B-frames in a fragmented MP4, as DASH sends it. */
    val video: ByteArray by lazy {
        unpack(
            """
            H4sIAAAAAAAC/5UVbUwTZ/ha1IGDgVOD2UDOyRaIpfRaQMScUhmCQwJLNn+ooby9u9Kzd73j7qW0ooLTzMVkxq8x1AXYYp06lbnpEDfjBxhZNGNxH+JC
            4hfBjxkXt2RbNmf3vC2dlWwme9t7n4/3+Xqf57nnKIpKc+GAKupKPkUZKQLhKZDVPAboXllRfBRFSbLPzVOPrbhbYWAI/x8tw+NSY+li6onLCAp3sIY8
            gC/HnrDPuCdY/39+i6OI4U2ZFxEgtMyPvVdWeH+9Lwxy3LykRU98Ii/ESi4BWilHXl4SiIyBkUWvC5ApPjlsNDaETD5ylsZrgismxMQGTaJH8fs6dkoA
            gzrW+RiZd5CPY/4zAcXwKwdYHpVIXAzytCQ6/daCvH9L1bRQCPZckCoxVBZPDF2jUusA3v1gcu0LJN1GsmVNz6wwGajx7h+vDn8C4ikq0tXRAMiTomOs
            xxgFWudi6ClArxzjGGQ4JTbVsk/wkypgLQypGPuxi23gMalWviyEIVkzYisD1dSQqkqxSvGipGOAx6CFScZTZJc7Nqud0GbhimDCN1KFEf440nEhQySE
            KdjF4zHRuLHW4KWoieMBnwjPKWPkdYCcxhMEUphC4DMRW1TyKMwc5UfppDH8KJ0YgeN6ZR5B/MYDE8aHQnuHSm+fGLlc3t1qGqQvz7z3E6ktnUNziibQ
            TEE+rdmsVivttOUXWPIRHJSbQSC3srq0LCePti8pAUle4OCgRFEDkuDCtNViseVYLdZ8YLoxVotycxsbG82kyRUJec2KVpdLvJjdWJZARlGxqHj1IppD
            TsSxDA2NzNpoXnBKCudhmSJLkYVGXiQFdIG1+IH2MwxDywLrFvy03uAEbDat6gFQhd2h8SxjtoASbLQs+gXeQSwSDYeGvHUCyxTQnFtTZOQAVYY0iSSJ
            OmCF/kKew6yF5upl2HkB8SsVr8BaGRN4dCEdO1TdI6ogOmqgXnUoLpcuYDbHSmO3Bho6a6UlRfEgNxCOKI+hdUnkhEcMC+3Vwj44UUaYxCF6saBJCISA
            75QaNBRwcIqsonBEkCJoLNELJkBQQ0TGpSFZIP6cDjUAuMiHccQjFYNBp8MpIuIJuljgCKdREOvc2AmYogpeR52iwmmEqYKqRwiAbZaxjGIOGDwkck7w
            ClwDZvMsdNg3Sagm6G5Q1jjHP5clihrHcpqLlp2QVXIpIEDNbKHryVVYi7kAUJXYDUPkZwvmAKJjQWXzaFGFEkE7QAXBF6qH6pNaUi3wClUIb62nOl7K
            WO/pfThJXVN1+pie0Rm3v6x1YXfz18K3z7ZZ41Z3frxPLl5l6So03T7btX+jbVdy0wZf+ua2tVyRDVUsnbtw3s83k3L/6L7evKc2+fSvn89o7/89eCVY
            cuSHNktP9jph3dYZHy6qCQx2dx890ZJ6tUM9t/90WcbRWTeHe6eXHD60dNkSccfgRTV7YOf2yrMvruhfVcwG91TMff5oUk//mb5al+lUctnQNj+iVM/Q
            /Tdem/2lUzq5MPNu21PzjU1V7147/82Bkda67abk/huDaxIvXHLZMjY+Z8gW8eY3dHze0LT8wY6/uqaZd6V/V5qVYUv7qmZk+ezZBw/miR27l20qqi2f
            fHggUH3Rlhss25I+MhI/VDNyKNV+ZCib2/7ZnNq3NyTtiUuuMw5tqR1eoGTfY1wXvHuzXn5Pe2WmY2tgd/O+zvdX/zJp6tIjJ/vXwhyYbt85U6oMSZeb
            8MY761amMfNvpB9ndjX31FzKvtTzkAwhe7vdvyn0xdS4IFBPG9qdKxY4zlxsnVNNRqt9p2vRXrt7x+L4Lm5eVR/a9uBk30dnbnR8as2zV+cPHCYq9vb1
            pZNMjcerBq4AmWBoD4KFY9/bI/r7QF8C/YpQy4SEBNnpe/XP366nHlozbBsubCPjOMHefq50qqmxo4WMXUP7LdAOErxEhs4HOAsDNDz+ARuF8dEP/xVD
            eObClNain4iSvwEAhSCjnQgAAA==
            """,
        )
    }

    /** AAC in a fragmented MP4. */
    val audio: ByteArray by lazy {
        unpack(
            """
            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
            QaQxYCx2JW7/ATamlQjlCgAA
            """,
        )
    }

    /** VP9 in WebM. */
    val vp9: ByteArray by lazy {
        unpack(
            """
            H4sIAAAAAAAC/5Nyvb94vlNbI6PTdyD+1Mji9LmRw6mppTw1KdepvZHJqbWRSSK4IZ2RAQRYhAV9Z5fs8t3dHby6RdRzZVrwmsaFEJ5YyLpsIO+Y7+4e
            IE8o5HB68JomRiUIVyZ4N1CyifnvG4g5DJEMtAIgVy3Qur6xmd/JwbehxSexLC3cEUy5dHY49DuAFYEce30d1C1+1xsZi492QPUzzmlkUNo6p7k0L6Wj
            kaGtNSw+LMCyuZFR+XFzC+vXhwwPJmxodNjV6DCrkSl0Q0vozkbG0HeNDDB/MTEwgLx+pbj4YvKB7mSEqekn5rgubnf1c/Z3cQ1yae8HOihZISczqayg
            QreswDL9xELXxR0uoUGOIZ7+fi7tkw0MrEDIUM8ABhjknbeVOtU8b2RY7NjQyMDQ0OTZ7MTA/IH5m4SFioxkAQPDhBpbV+sfZr8ZGOp86z+ZsEU1vlo9
            X9bO01nikHrQbs6699uUgiZ+9LF0iKh6s+fb2ow1hQuv6D52kMzZ8vWqWd7Ev0c1ll1R13m07Mz2dG63fc3dVnZTE6Qn3fOSW9NkJHfn+OncdinF7Rmu
            nIwLJpd3nZfcvoBJSWtvuE1B3DrfOI/j5/7E//e81Nfu8qXTmm2C6Qburjnmf3QEreYuWaoUJPuxhV3u/1fZvWkhz4Mer4+yfdr82rXh1ZNnZddkZl4+
            afOGjS28covyCq98xq/Jj+on+VhtZRbO3eS2UyKw40frt/3fyqySVhtsP9LdnP/m+YbWxOtPz7gsDCiXVkjinOZSWXPtza/VpR25kmEe32o0wo0vZve1
            7iprybqXK6189iGL6PbobfkGUzW/OH2sC1uwadaZgPn2vWJnxfZ8vVoh6KvOrSw1u1h20cYVu9NXOBXN4C6xdC594VJs80VxOoPpm2NuV4Q3lTGbNTxx
            PTzteeGL3zJJSxoYFk9uZEhhaGNwmCTDEP+AgVmBgSGkYPH0RoYTMEEGsGCV9f3nTyMWz2hk1EFVXeXJ9k5jL8PiOY2MEyAyErEHIDIe76/ueLWz8tu0
            BUBbGL9g2DK3kSkCIsgCswVomPbEb3YOd2+CXMa0ByzNg6RnQyOQARZkiW5gYC4A6ZHoWi590Fqxfb5A9Ns9y7RZHhtwxE1hP+2gurbDrQFoDHMLutWg
            bDxxd//mRobtXcDi4mMTY/WHRmYAxVhXl0MEAAA=
            """,
        )
    }

    /** Opus in WebM. */
    val opus: ByteArray by lazy {
        unpack(
            """
            H4sIAAAAAAAC/7WVj09TVxTH322hlg20OHHIRBgbuuHUVqerZri2tDp+iwUmTu34ZRUm1AAiZEpvi20VAYEhIgwobwuKHQpaCDYq/lyJqSsbioqCiEZF
            ZCg4ZfHH7m372r/AmzbN+Z7vOZ9z7mvyvET9ZK1ABYHgBfo+g06CMcgUKPKzkxO2CNQo3AVpnmK5FBD4MOLcw6syT4YbCsRH8j2CD28U66DWGk2PbkpF
            0aVww14UTY0+LxXrFOBrazhTbEBJBSNo2NqHiCPe1cFT1QX0NCunCHjh8vyw+G0bv+NbfoS7NbxiucWEh33aZJtlUw8EGRc1tnpQDQk/fbUyKy1JAwmV
            ii+JXBUjjm1UJs6vizXkO104QSgh7ZNBZT7gzCMGSmoh0Gt4D2SW4oQkyIoZgURifVmkLCvj2+T4JAC4QG6wZPGldGVkXEnsKEh08KTGShGpFkUERQpF
            q4XqvWjURN8fNyekowZSo1ZEaoQxq/nRwZERQnUZm70Mfzjz2Wwu23IIn6DWLOGRB5AgqyBByJmKu1+KRGsOtt3RxNdoH15TPxqgt6ytI9FaHnImyZ+1
            s+NFw9i5W/0t798cK17Reavd/5+/yApIfC5n/iJpesVYEZhLMw+VKfOg0DSd3A+JQJw4lr2wcV1oJW+GSZBT1HiAPAiJKErfcLincGRrrPtZ88S6jjYe
            rkm25haszNVHZCwfYqv7jvBwTY69prhbBqLeGvdnCoycPzPxAIUoR6tg3Ojtjmxo95bUJ5z7tOEtbqaVM6v3zR2MWLt9ZmVpyCFnMD1bQx6AhJ7Sc+8V
            aZe3Ra4/pt8BePgaOi2ZNbIrKeUhzedg2ePLezacWH39VAf5MyRu29u55/GGtzF/GsWQp/Zmdy/0hSkOeQSEMMlKCJztbu/H2ietrNN5qR7K5N2oBMyw
            p1iDUTNjXoJ5kn1Yn2fVw70ny3y9bu7yf9CiGkXzAj41Ver3I8Zy70NuK8dNeTwMibHD/2t6w9df3hZPSPsUZjQt2GxPzdGyXIbDPmSR5RDscBTsPjhp
            v+ucgF/JMghKKLKL621uziJdHfb+ZscG39iu9whIfzWbLIWg3bHwpbAeDY8sgcCEHkGK09Hclp0dzz6buI6eChiw/i1oizyXLNPlvQxpLSrQemHvc4u3
            +f5x3ydpzN4mtDjNxSoZaPtUx511YkYg7E1DE9C8HdYsiXlVTWfHGLZzHHL6VwNxd6KkXTloZZrIgby49PXU9/4uRfPS4uRMrt/zGs5iOrzRyDnjiTts
            QZpPa31NqETcPJrteTNq1r912Att3sAliRVSMlCO7oZWTmnBzOvP5jImtmPjYau4gJPTmdK91FiC8adsxqXrfKaNxGS68s14hy4KNdRZ3/922njUUR26
            Bdp9m5nb375mKNQf10/YJPbEePJCt/XzdTKk0t1spIVbPvoiWP7ateAYVj+mWN+A2CSdKfS0DLHoix1rPdro3D650O0eYtGDKdbJ80Nrzb5oKfp6inXt
            9cpKroTzEotbqaXMhbdUXWHjLEzaZXNyGBVn5FParxT5YlKljbTJr0Xj1ND08ANXMyb9TpFqdcbuPh5uepaqd7rQkOXV+8cQbnqVWqqeO8i8U+MeMlyn
            1aK2jwgmY7ZJKVapCU/3blb4VZ6sCk7Kqs8nTG9+wC+DEkPxcUi07UEvnacKUDoK6f8DWVT5c4kGAAA=
            """,
        )
    }

    private fun unpack(text: String): ByteArray = GZIPInputStream(Base64.getMimeDecoder().decode(text).inputStream()).use { it.readBytes() }
}
