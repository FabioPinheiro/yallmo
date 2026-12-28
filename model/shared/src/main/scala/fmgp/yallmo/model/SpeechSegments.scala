package fmgp.yallmo.model

/** Portable, transient client-side segmentation of already prepared visible text. Offsets are UTF-16 indices. */
object SpeechSegments {
  val DefaultMaxCodePoints = 120
  final case class Segment(text: String, nextOffset: Option[Int])

  def next(text: String, offset: Int, maxCodePoints: Int = DefaultMaxCodePoints): Option[Segment] = {
    require(maxCodePoints > 0)
    require(
      offset >= 0 && offset <= text.length &&
        (offset == text.length || !text.charAt(offset).isLowSurrogate)
    )
    var start = offset
    while start < text.length && text.charAt(start).isWhitespace do start += 1
    if start == text.length then None
    else {
      var end = start
      var count = 0
      var sentence = false
      while end < text.length && count < maxCodePoints && !sentence do {
        val ch = text.charAt(end)
        end += (if ch.isHighSurrogate && end + 1 < text.length && text.charAt(end + 1).isLowSurrogate then 2 else 1)
        count += 1
        sentence = ".!?".contains(ch) && (end == text.length || text.charAt(end).isWhitespace)
      }
      if end < text.length && !text.charAt(end).isWhitespace then {
        var word = end
        while word > start && !text.charAt(word - 1).isWhitespace do word -= 1
        if word > start then end = word
      }
      var following = end
      while following < text.length && text.charAt(following).isWhitespace do following += 1
      Some(Segment(text.substring(start, end).trim, Option.when(following < text.length)(following)))
    }
  }
}
