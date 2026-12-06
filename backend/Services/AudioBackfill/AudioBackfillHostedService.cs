using System.Threading.Channels;
using Microsoft.EntityFrameworkCore;
using WebMusic.Backend.Data;
using WebMusic.Backend.Services.StorageRead;

namespace WebMusic.Backend.Services;

public enum AudioBackfillStartResult
{
    Accepted,
    AlreadyRunning,
    ShuttingDown
}

/// <summary>
/// Runs audio-metadata backfills off the request thread.
///
/// Deliberately NOT routed through <see cref="BackgroundTaskQueue"/>: that queue is consumed
/// sequentially by JobWorker, so a multi-hour backfill parked there would block scans, AI batches,
/// lyrics jobs and favourites enrichment behind it. This service owns its own channel and still
/// serialises backfills against each other, because two concurrent runs on the same NAS are exactly
/// the session churn that caused the 40-70% timeout rate.
///
/// The HTTP layer returns 202 immediately; nothing here is bound to a request timeout. A run stops
/// only on an explicit cancel, on app shutdown, or on its own circuit breaker.
/// </summary>
public sealed class AudioBackfillHostedService : BackgroundService
{
    private readonly Channel<AudioBackfillOptions> _channel =
        Channel.CreateUnbounded<AudioBackfillOptions>(new UnboundedChannelOptions
        {
            SingleReader = true
        });

    private readonly IServiceScopeFactory _scopeFactory;
    private readonly AudioBackfillStateService _state;
    private readonly IStorageReadRouter _readRouter;
    private readonly ILoggerFactory _loggerFactory;
    private readonly ILogger<AudioBackfillHostedService> _logger;

    public AudioBackfillHostedService(
        IServiceScopeFactory scopeFactory,
        AudioBackfillStateService state,
        IStorageReadRouter readRouter,
        ILoggerFactory loggerFactory,
        ILogger<AudioBackfillHostedService> logger)
    {
        _scopeFactory = scopeFactory;
        _state = state;
        _readRouter = readRouter;
        _loggerFactory = loggerFactory;
        _logger = logger;
    }

    /// <summary>
    /// Queues a run. Returns <see cref="AudioBackfillStartResult.AlreadyRunning"/> when this source
    /// already has a queued or running backfill, so the caller can answer 409 instead of stacking a
    /// second worker on the same share.
    /// </summary>
    public AudioBackfillStartResult Start(AudioBackfillOptions options)
    {
        options.Normalize();

        var run = _state.Get(options.SourceId);
        if (!run.TryBegin(options)) return AudioBackfillStartResult.AlreadyRunning;

        if (!_channel.Writer.TryWrite(options))
        {
            run.Finish("failed", "backfill queue is closed", AudioBackfillService.ExitFatal);
            return AudioBackfillStartResult.ShuttingDown;
        }

        return AudioBackfillStartResult.Accepted;
    }

    /// <summary>Requests a graceful stop. The loop flushes what it has and exits resumably.</summary>
    public bool RequestStop(int sourceId)
    {
        var run = _state.Get(sourceId);
        if (!run.IsActive) return false;
        run.RequestStop();
        return true;
    }

    protected override async Task ExecuteAsync(CancellationToken stoppingToken)
    {
        _logger.LogInformation("AudioBackfillHostedService started.");

        try
        {
            await foreach (var options in _channel.Reader.ReadAllAsync(stoppingToken))
            {
                var run = _state.Get(options.SourceId);
                try
                {
                    await RunOneAsync(options, run, stoppingToken);
                }
                catch (OperationCanceledException)
                {
                    // Either an explicit cancel or app shutdown. Both leave the run resumable: rows
                    // that were never stamped stay pending and the next run picks them up.
                    _logger.LogInformation("Audio backfill for source {SourceId} was cancelled.", options.SourceId);
                    run.Finish("stopped", "cancelled", AudioBackfillService.ExitStopped);
                }
                catch (Exception ex)
                {
                    // Never let one bad run kill the hosted service; the queue must keep draining.
                    _logger.LogError(ex, "Audio backfill run for source {SourceId} crashed.", options.SourceId);
                    run.Finish("failed", $"{ex.GetType().Name}: {ex.Message}", AudioBackfillService.ExitFatal);
                }
            }
        }
        catch (OperationCanceledException)
        {
            _logger.LogInformation("AudioBackfillHostedService stopping.");
        }
    }

    private async Task RunOneAsync(AudioBackfillOptions options, AudioBackfillRun run, CancellationToken stoppingToken)
    {
        // A stop requested while the request was still queued must not start a run at all.
        if (run.Token.IsCancellationRequested)
        {
            run.Finish("stopped", "stopped before it started", AudioBackfillService.ExitStopped);
            return;
        }

        using var scope = _scopeFactory.CreateScope();
        var db = scope.ServiceProvider.GetRequiredService<AppDbContext>();
        var smb = scope.ServiceProvider.GetRequiredService<ISmbService>();

        var source = await db.ScanSources
            .Include(s => s.StorageCredential)
            .FirstOrDefaultAsync(s => s.Id == options.SourceId, stoppingToken);

        if (source == null)
        {
            run.Finish("failed", $"scan source {options.SourceId} not found", AudioBackfillService.ExitFatal);
            return;
        }

        var journal = new AudioBackfillAttemptStore(options.AttemptJournalPath);
        journal.Load();

        // App shutdown and an explicit cancel must both stop the run, and both must leave the run
        // resumable rather than half-committed.
        using var linked = CancellationTokenSource.CreateLinkedTokenSource(stoppingToken, run.Token);

        // Global config-driven read routing: any source with a verified mount mapping in auto mode
        // uses local mount; unmapped sources stay on SMB automatically.
        var service = new AudioBackfillService(
            options,
            run,
            _loggerFactory.CreateLogger<AudioBackfillService>(),
            db,
            smb,
            source,
            journal,
            linked.Token,
            _readRouter,
            allowLocalRouting: true);

        var exitCode = await service.RunAsync();
        _logger.LogInformation("Audio backfill for source {SourceId} exited with code {ExitCode}.",
            options.SourceId, exitCode);
    }
}
