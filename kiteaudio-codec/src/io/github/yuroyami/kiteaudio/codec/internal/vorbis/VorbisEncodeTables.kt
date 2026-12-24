package io.github.yuroyami.kiteaudio.codec.internal.vorbis

/**
 * The codeword lengths of the encoder's residue books, a base 36 digit for
 * each entry.
 *
 * They are Huffman codes for how often this encoder used each entry on its own
 * test material: instruments rendered from a sound font, drums, synthesized
 * speech and mixes of them, over the whole quality range. Every entry was
 * counted at least a little, so each has a codeword and any value can be coded.
 *
 * [classWords] is the classification book. [books] holds the lattices in the
 * order in which [VorbisEncoderSetup] lists its classes and their passes.
 */
internal class VorbisEncodeTables private constructor(val classWords: String, val books: List<String>) {
    companion object {
        /** For type 2, where a coupled pair is interleaved: magnitude, angle, magnitude, angle. */
        val INTERLEAVED = VorbisEncodeTables(
            classWords = "1578899ae57899aabe69aabbbcf79aabcbbe7aabbcbbf9abbbcccg89bbbcabdabcccdedfjfgggefgj4689acbbj6799ac" +
                "bbf89aacdccf99aabcbdf9abbbdcbgbbcccddbfacdbbdaccccccdddbdgjjjgjghg689abddeg88aabcccf9aabcecdgaab" +
                "abdccfbbcbbcccfcddccddcfbcdccdbcfddedcdfbejijjjjggj79aabccdj99aabddceaaaabdcdfaaaabcbcfbbbabcbch" +
                "cccbbcecjbbdbccbcfccddbcdbdjhjjjjghj7ababccdj9bbbbdcdfbbcbbddehbbbabcbbgbbbbabbcecdecbcecfcccbbc" +
                "adebcccbccadjjjggjggj9cdeccccjacddddecjcdedceedjcddccdddgeddcbcechdddccbdcgdeddcdcejccddcbebeffe" +
                "efejej8bccceccj9acccecdgbbddcecfjbbcccebefcdcbbdbegdffdddcdjcccbbc9cdefgdddccfeeeeegddf9bddddecj" +
                "aacddeecfcbcddffchebdccdecgdddccdgchfegcccfbfefefcdddjdddcbbc9chdeddefcdbegjgjgjjbbfhghgfjdceffj" +
                "hgjeddeehjjgjeedgjggjgfghfjgfggeddehbffjeefdeechjfjffgbea",
            books = listOf(
                // Values up to 1, each on its own.
                "9g9a5aagaggggggggg9g9a5aagaaga858aga5g54145g5aga858agaagab5a8g8gggggggggagaa5a8g8",
                // Values up to 2, each on its own.
                "67a6665a565414465a566a996",
                // Values up to 4, each on its own.
                "899ggg998a78ggg87a9878g87898775g57787665156578775f5778987fff789b78fff87a89fffff98",
                // Values up to 8, each on its own.
                "adccbjjjjjjjbccdac9bbbjjjjjjjbbb9ccb9bbajjiiiabb9bcccb8aaiiiiiaa8bcccbba9baiiiab9abbcbbaab8aiiia" +
                    "8baabbbaa9a988i889a9aaba9989985i5899899a99878875157887899a9989885i5889899aaaa9aa7iii7aa9aaabbaaa" +
                    "99iii98aaabbccba9biiiiib9abccccb8aaiiiiiaa8bcccc9bbiiiiiiibb9ccc9cbbiiiiiiibbc9caccbiiiiiiiiibcc" +
                    "a",
                // Values up to 22, in steps of 5.
                "9aaggg9a9b88bgb88ba867g768a9765g56799765156799775g5779b968g859bb78cfb87b9aafffaa9",
                // Values up to 22, each on its own.
                "6787664746751576474668886",
                // Values up to 59, in steps of 7.
                "jjjgjjjjjjjjjgjjiigiiiiiiiiiiiiigiigfefiiiiiiifefgiiigiidiiiiidiigiiffiddcciiiccddiffeddgdicgigc" +
                    "idgddedbbbbcbbibbcbbbbdbaa98888f88889aaba998765313467899abaa99898i89899aabcccbbdbcibbdbbcccgdcdc" +
                    "eeiiieecdcdgfeeecdeiiiedceeefgeiihiiiiiiihiiegiiiefiiiiiiifeiiigifgiiiiiiiiigfigiihiiiiiiiiiiihi" +
                    "i",
                // Values up to 59, each on its own.
                "8899988888888876686675541455776866788888889899989",
                // Values up to 144, in steps of 17.
                "cefdfjjjjiiifdfecfceediiiiiiideecffeacdciiiiicdcaefeddabcfiiifcbaddeedeb9aciiica9bedeeddcb89cic9" +
                    "8bcddeedccaa78i87aaccdedcba997565799abcdeba98975157989abecbba998464899abbcdccbaa68i86aabcccdddcb" +
                    "89cic98bcddddddc9abiiiba9cdddfieacciiiiiccaeifgdacediiiiidecadgdccdeiiiiiiiedccdbfeefiiiiiiifeef" +
                    "b",
                // Values up to 144, each on its own.
                "89a9aabbabbaa9a9898999aabaaaa99989a9899abbabba9989aa99899aabaa99899aa999788bbb887999aaaa9978aaa8" +
                    "799aaaaa999867a768999aaa9999885a5889999aaaa99987278999aaaaaa99885a58899aaaa999986aaa689999aaa999" +
                    "78bab87999aaa9a978ababa879a9a999899bbabb99899999899abaaaba998999899aabbbbbaa99898999aabbabbaa999" +
                    "8",
                // Values up to 2456, in steps of 289.
                "bbbba7531246aaaaa",
                // Values up to 2456, in steps of 17.
                "9abbcdeeceedcbba9b9bccieiiidiccb9bbaaccedcicdeccaabbbcabbciiicbaacbbcbcb9bbdddbb9bcbcbbcca9acbca" +
                    "9accbbaaabba89c98abbaaaaa9999968699999aa66655554245555666aaa9a9868689a9aaaaabbaa89b98aabbaababaa" +
                    "8abcba8aababbbba9bbcccbb9abbbcba9aaeedeeaa9abcca9bbedcdcdebb9aca9abcdedidedcba9a9babdiiiciiidbab" +
                    "9",
                // Values up to 2456, each on its own.
                "9aaabaababaabaaa9a9aaaabbbbbaaaa9aa99a9aabbbaa9a99aaaa9aaaaaaaaa9aaaaaba9aaaaaaa9abaaaa9b999aaa9" +
                    "99b9aaa9aaa989a989aaa9a99999987a78899999555555553555555559a9aa987a789aa9a99aaa998aaa899aaa9aa9aa" +
                    "99aba99aa9aaaaaa9aaabaaa9aaaaaab9a9abbba9a9aaaab9aabaaaaabaa9ba99aaaaaaaaaaaaa999aaaaaababaaaaaa" +
                    "9",
            ),
        )

        /** For type 1, where each channel is a vector of its own. */
        val SEPARATE = VorbisEncodeTables(
            classWords = "1577899be4689a9abe69aabbbcg79aabbbcg79bbbbbcf89abbbbbeaabbbcccdbcddddeeggfgjjfhjj4689abbcg679aba" +
                "bcf89aabbcdf9abbbbcdgabbbcbccgabbbbbbbeacdccbbbeddeeddddehjjhjjhjj78aabccdf89aacccdfaabbccceiabc" +
                "bcbddfbcccccddfbbcbcbccfccdcdcccedeeeedccfjhjjjjggg79aabbcdh99abccccgbabbcccdfbbbbbbccgbbcccbddg" +
                "cccbcbbcgbcccccccecddddcddfjhhjjjhjh8abbbbdfjabcbcbcdjccccccdeibccbcbcefbccccbcejbcdccbcdhccddcb" +
                "ccfccdddccdfgjhjjhhgh8bccbbcfjaacccccdhbbccccdejcbcccbcdhccdcbbcdhcccbbabcfddcccbbcfdcdccbcbfgdh" +
                "eeefdh9bdedccdhaacddcddgccddedeejccdddccejdeedcccdhccdccbbchcdedccbcfeddddbcbffefeedeefaceefeedj" +
                "aaddeefdiccddedffhdccdfddehddededeehecddccccjdddcdcccffdeddcbbdigfegffddbejjjjjjjcceiijhfjedfeih" +
                "hjhgefejghhjjfggjgjjjgeehfeffjjegffffffhfgifdecejihiheddb",
            books = listOf(
                // Values up to 1, each on its own.
                "dadb7bdadc9c949c9cdadb7bdada8a959a8a757414757a8a959a8adadb7bdadc9c949c9cdadb7bdad",
                // Values up to 2, each on its own.
                "8747868586451546858687478",
                // Values up to 4, each on its own.
                "aa98789aaa9876789a98a979a8987985897865751575687985897898a979a89a9876789aaa98689aa",
                // Values up to 8, each on its own.
                "dcccbbba8abbbcccdcecbbaaa8aaabbcdccccbbaa979aabbcccccbbaa98789aabbccbbaadcba8abcdaabbbaaabhba8ab" +
                    "hbaaabaa99bcha7ahcb99aaa998aaa858aaa899a98779875157897789a998aaa858aaa899aaa99bcha7ahcb99aabaa9b" +
                    "hba8abhb9aabbbaadcba8abcdaabbccbbaa98789aabbccccbbbaa979aabbbcccdcbbaaa8aaabbcdcdcccbbba8abbbccc" +
                    "d",
                // Values up to 22, in steps of 5.
                "cba989abcbb98689bba9875789a987858789865515568987858789a9875789aba98689abcba989abc",
                // Values up to 22, each on its own.
                "6555665456542456545665556",
                // Values up to 59, in steps of 7.
                "dedfeecdbdceefdededefdcdbabdcdfedededcbcba9abcbcdedfdccbbba8abbbccdfeccbba98789abbcceecbbaaa979a" +
                    "aabbceccba9a9868999abcccba98987578989abcba9877651567789abcba98987578989abcccba999868999abccdcbba" +
                    "aa979aaabbcdeccbba98789abbccefdccbbba8abbbccdfdedcbcba9abcbcdededefdcdbabdcdfedededfeecdbdceefde" +
                    "d",
                // Values up to 59, each on its own.
                "7775777676567676656676552556766566767656767775777",
                // Values up to 144, in steps of 17.
                "eeddddccbccddddeefeeddcbbabbcddeefeddccbbaaabbccddefddcbbaa8aabbcddfddccbaa9799abccddccbbaaa979a" +
                    "aabbcccbba999878999abbcbbaa888656888aabbba9877751577789aabbaa888656888aabbcbba999878999abbcccbba" +
                    "aa979aaabbccddccba99799abccddfddcbbaa8aabbcddfeddccbbaaabbccddefeeddcbbabbcddeefeeddddccbccdddde" +
                    "e",
                // Values up to 144, each on its own.
                "9999999989999999999999999999999999999999998999999999999898989898999999988888788888999a9998998889" +
                    "98999a9999898878898999999988887678888999998778753578778999998888767888899999998988788989999a9998" +
                    "99888998999a999888887888889999999898989898999999999999899999999999999999999999999999999989999999" +
                    "9",
                // Values up to 2456, in steps of 289.
                "bbbba7531246aaaaa",
                // Values up to 2456, in steps of 17.
                "aa9aa9999999aa9aaaaaa9a99999a9aaaa9aa9aa99999aa9aa9aaa9a9999999a9aaaa999999888999999a99999988888" +
                    "999999999999887889999999999987666789999989988875257888998999998766678999999999998878899999999999" +
                    "988888999999a999999888999999aaaa9a9999999a9aaa9aa9aa99999aa9aa9aaaa9a99999a9aaaaaa9aa9999999aa9a" +
                    "a",
                // Values up to 2456, each on its own.
                "998999998999998999898988999889898999999888988899999988989988899898899989898888898989989899988888" +
                    "999898999898887888989999889888767888988988888776467788888988988876788898899998988878889899989899" +
                    "988888999898998989888889898999889899888998988999999888988899999989898899988989899989999989999989" +
                    "9",
            ),
        )
    }
}
