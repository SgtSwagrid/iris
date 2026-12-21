package com.alecdorrington.iris
package prompt

/**
  * The thought a thinking model should give a request, from least to most. Less
  * is quicker and cheaper, and leaves more of the token limit for the answer;
  * more may answer a hard request better. A model that cannot be told refuses
  * the request with [[ApiError.Unsuccessful]].
  *
  * OpenAI's models that go no higher than [[High]], such as GPT-5, are sent it
  * for [[Max]]. Gemini is sent a thinking level, [[Max]] as `xhigh` or as
  * `high` on the models going no higher, such as Gemini 4 Carbon, and Gemini
  * 2.5 a thinking-token budget.
  */
enum Effort:

  /** As little thought as the model gives. */
  case Low

  /** Some thought. */
  case Medium

  /** Thorough thought. */
  case High

  /** As much thought as the model gives. */
  case Max
