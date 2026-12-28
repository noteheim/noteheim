/* How much a recording is amplified, so that speech is as loud from every microphone. The same as in Level.kt of the Android app. */

/** The power of loud syllables afterwards. */
export const LOUD = 0.05;
/** 36 decibels. With more of it there is only noise. */
const MOST = 63;
/** Nothing quieter than this is speech. */
const SILENCE = 1e-7;

export class Level {
  private before = [0, 0, 0, 0];
  private noise = 0;
  private speech = 0;

  /** Gets the power of the next 50 ms, says how many times bigger the wave has to be. */
  next(now: number) {
    // The middle one of five, so that a knock on the microphone doesn't make everything after it quiet.
    const power = [...this.before, now].sort((a, b) => a - b)[2];
    this.before = [...this.before.slice(1), now];
    // A microphone that is only starting gives zeros.
    if (power > 1e-10) this.noise = Math.max(SILENCE, Math.min(power, this.noise * 1.005 || power));
    // Only speech changes it. A fan is always the same, and in a pause the noise doesn't grow.
    if (power > this.noise * 8) this.speech = power > this.speech ? power : this.speech * (power / this.speech) ** 0.02;
    return this.speech ? Math.min(MOST, Math.sqrt(LOUD / this.speech)) : 1;
  }
}
