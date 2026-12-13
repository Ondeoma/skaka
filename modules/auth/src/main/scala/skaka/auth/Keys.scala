package skaka.auth

import java.nio.charset.StandardCharsets.UTF_8
import java.util.{Base64, UUID}

/** skaka の API トークン（skaka_ で始まる）. */
object ApiKeys extends sbirds.auth.ApiKeys("skaka_")

/**
 * skaka の秘密の値の暗号化（鍵は SECRET_KEY. salt はなし. 変えると保存済みの値を復号できなくなる）.
 * 連携のトークン（skuaka_link・skakapo_link・skawau_link の token_enc. bytea）を、sbirds-lib の v2 の文字列を UTF-8 にしたバイト列で持つ.
 * 文脈は「表.token_enc:利用者の ID」. previous は前の SECRET_KEY（SECRET_KEY_PREVIOUS. 読むときだけ使う）.
 *
 * 前の形（12 バイトの IV + 暗号文の生のバイト列. lib の v1 から接頭辞と base64 を外したもの）も読む.
 * 起動のときに lib の `SecretRewrap`（`bytes = true` の列. 列の一覧は `SecretBox.Tables`）で v2 に書き直す.
 */
final class SecretBox(secret: String, previous: List[String] = Nil) {

  /** lib の SecretBox（起動のときの書き直し `SecretRewrap` に渡す）. */
  val lib: sbirds.auth.SecretBox = new sbirds.auth.SecretBox(secret, "", previous)

  def seal(plain: String, table: String, userId: UUID): Array[Byte] =
    lib.encrypt(plain, SecretBox.context(table, userId)).getBytes(UTF_8)

  /** 鍵・文脈が違う・壊れているときは None. */
  def open(box: Array[Byte], table: String, userId: UUID): Option[String] = {
    val context = SecretBox.context(table, userId)
    // v2 は文字列として開く. 前の形の IV がたまたま "v2:" で始まることもあるので、開けなければ前の形としても試す
    val v2 = Option.when(box.startsWith(SecretBox.V2))(lib.decrypt(new String(box, UTF_8), context)).flatten
    v2.orElse(lib.decrypt("v1:" + Base64.getEncoder.encodeToString(box), context))
  }
}

object SecretBox {
  private val V2 = "v2:".getBytes(UTF_8)

  /** 連携のトークンを持つ表（どれも user_id が主キーで、token_enc〔bytea〕が暗号文）. */
  val Tables: List[String] = List("skuaka_link", "skakapo_link", "skawau_link")

  /** 暗号化の文脈（AAD）: 表・列（token_enc）・利用者の ID. */
  def context(table: String, userId: UUID): String = sbirds.auth.SecretBox.context(table, "token_enc", userId)
}
