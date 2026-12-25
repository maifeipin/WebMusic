using Microsoft.AspNetCore.Authorization;
using Microsoft.AspNetCore.Mvc;
using Microsoft.EntityFrameworkCore;
using WebMusic.Backend.Data;

namespace WebMusic.Backend.Controllers;

/// <summary>
/// Minimal unauthenticated health probe for uptime monitoring and deployment checks.
/// Intentionally exposes only database reachability status with zero sensitive metadata.
/// </summary>
[ApiController]
[Route("api/health")]
[AllowAnonymous]
public class HealthController : ControllerBase
{
    private readonly AppDbContext _db;
    private readonly ILogger<HealthController> _logger;

    public HealthController(AppDbContext db, ILogger<HealthController> logger)
    {
        _db = db;
        _logger = logger;
    }

    [HttpGet]
    [ResponseCache(NoStore = true, Location = ResponseCacheLocation.None)]
    public async Task<IActionResult> Get(CancellationToken cancellationToken)
    {
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
        cts.CancelAfter(TimeSpan.FromSeconds(3));

        try
        {
            var canConnect = await _db.Database.CanConnectAsync(cts.Token);
            if (!canConnect)
            {
                return StatusCode(StatusCodes.Status503ServiceUnavailable, new { status = "unhealthy" });
            }

            await _db.Database.ExecuteSqlRawAsync("SELECT 1", cts.Token);
            return Ok(new { status = "ok" });
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "Health check failed.");
            return StatusCode(StatusCodes.Status503ServiceUnavailable, new { status = "unhealthy" });
        }
    }
}
