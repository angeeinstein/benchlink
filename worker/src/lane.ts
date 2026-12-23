// Requests that wait for their turn: at most `limit` run at the same time, the others wait in the
// order they came. A device has one lane for everything (limit 1) and one for the actions that it
// marks as `concurrent` (PROTOCOL.md section 3.4).

interface Job<T> {
  run: () => Promise<T>;
  resolve: (r: T) => void;
  timer: ReturnType<typeof setTimeout>;
}

export class Lane<T> {
  private readonly waiting: Job<T>[] = [];
  private running = 0;

  /** [fail] makes the result for a request that waited too long or whose run threw. */
  constructor(
    private readonly limit: number,
    private readonly maxWaitMs: number,
    private readonly fail: (error: string) => T,
  ) {}

  get length(): number {
    return this.waiting.length;
  }

  get busy(): boolean {
    return this.running > 0;
  }

  run(run: () => Promise<T>): Promise<T> {
    return new Promise((resolve) => {
      const job: Job<T> = {
        run,
        resolve,
        timer: setTimeout(() => {
          const i = this.waiting.indexOf(job);
          if (i < 0) return;
          this.waiting.splice(i, 1);
          resolve(this.fail(`device busy: request waited more than ${this.maxWaitMs / 1000} s in the queue`));
        }, this.maxWaitMs),
      };
      this.waiting.push(job);
      void this.pump();
    });
  }

  private async pump(): Promise<void> {
    if (this.running >= this.limit) return;
    const job = this.waiting.shift();
    if (!job) return;
    clearTimeout(job.timer);
    this.running++;
    try {
      job.resolve(await job.run());
    } catch (e) {
      job.resolve(this.fail(`hub error: ${String(e)}`));
    } finally {
      this.running--;
      void this.pump();
    }
  }
}
