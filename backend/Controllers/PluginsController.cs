using Microsoft.AspNetCore.Authorization;
using Microsoft.AspNetCore.Mvc;
using Microsoft.EntityFrameworkCore;
using WebMusic.Backend.Data;
using WebMusic.Backend.Models;
using System.Net.Http;
using System.Text;
using System.Threading.Tasks;

namespace WebMusic.Backend.Controllers;

[ApiController]
[Route("api/plugins")]
[Authorize]
public class PluginsController : ControllerBase
{
    private static readonly HashSet<string> BlockedForwardRequestHeaders = new(StringComparer.OrdinalIgnoreCase)
    {
        "Host",
        "Content-Type",
        "Content-Length",
        "Cookie",
        "Authorization",
        "X-CSRF-Token",
        "Origin",
        "Referer",
        "X-Forwarded-For",
        "X-Forwarded-Proto",
        "X-Forwarded-Host",
        "X-Real-IP"
    };

    private static readonly HashSet<string> BlockedForwardResponseHeaders = new(StringComparer.OrdinalIgnoreCase)
    {
        "Set-Cookie",
        "Transfer-Encoding",
        "Connection",
        "Keep-Alive",
        "Proxy-Authenticate",
        "Proxy-Authorization",
        "TE",
        "Trailers",
        "Upgrade"
    };

    private readonly AppDbContext _context;
    private readonly IHttpClientFactory _httpClientFactory;
    private readonly ILogger<PluginsController> _logger;
    private readonly IHostEnvironment _env;

    public PluginsController(AppDbContext context, IHttpClientFactory httpClientFactory, ILogger<PluginsController> logger, IHostEnvironment env)
    {
        _context = context;
        _httpClientFactory = httpClientFactory;
        _logger = logger;
        _env = env;
    }

    [HttpGet]
    public async Task<ActionResult<IEnumerable<PluginDefinition>>> GetPlugins()
    {
        return await _context.Plugins.ToListAsync();
    }

    [HttpPost]
    [Authorize(Roles = "Admin")]
    public async Task<ActionResult<PluginDefinition>> AddPlugin(PluginDefinition plugin)
    {
        _context.Plugins.Add(plugin);
        await _context.SaveChangesAsync();
        return CreatedAtAction(nameof(GetPlugins), new { id = plugin.Id }, plugin);
    }

    [HttpDelete("{id}")]
    [Authorize(Roles = "Admin")]
    public async Task<IActionResult> DeletePlugin(int id)
    {
        var plugin = await _context.Plugins.FindAsync(id);
        if (plugin == null) return NotFound();

        _context.Plugins.Remove(plugin);
        await _context.SaveChangesAsync();
        return NoContent();
    }

    // Proxy Implementation
    // Route: /api/plugins/{id}/proxy/{*path}
    // Forwards request to Plugin BaseUrl + Path
    [AnyMethod] // Custom attribute workaround or just accept All
    [Route("{id}/proxy/{**path}")]
    public async Task<IActionResult> Proxy(int id, string path)
    {
        var plugin = await _context.Plugins.FindAsync(id);
        if (plugin == null) return NotFound("Plugin not found");
        if (!plugin.IsEnabled) return StatusCode(503, "Plugin is disabled");

        // Construct Target URL
        var targetUrl = $"{plugin.BaseUrl.TrimEnd('/')}/{path}";
        var query = Request.QueryString.Value; // Forward query params
        if (!string.IsNullOrEmpty(query)) targetUrl += query;

        _logger.LogInformation($"Proxying Plugin Request: {Request.Method} {path} -> {targetUrl}");

        var client = _httpClientFactory.CreateClient();
        
        // Create Request
        var requestMessage = new HttpRequestMessage();
        requestMessage.RequestUri = new Uri(targetUrl);
        requestMessage.Method = new HttpMethod(Request.Method);

        // Copy Content (if any)
        if (Request.Body != null && (Request.Method == "POST" || Request.Method == "PUT"))
        {
            var streamContent = new StreamContent(Request.Body);
            requestMessage.Content = streamContent;
            if (Request.Headers.ContainsKey("Content-Type"))
                 requestMessage.Content.Headers.TryAddWithoutValidation("Content-Type", Request.Headers["Content-Type"].ToArray());
        }

        // Copy Headers (Selectively — NEVER forward admin Cookie, Authorization, CSRF, or proxy headers)
        foreach (var header in Request.Headers)
        {
            if (BlockedForwardRequestHeaders.Contains(header.Key)) continue;
                
            requestMessage.Headers.TryAddWithoutValidation(header.Key, header.Value.ToArray());
        }

        try 
        {
            var response = await client.SendAsync(requestMessage, HttpCompletionOption.ResponseHeadersRead);
            
            // Stream back response (strip Set-Cookie & hop-by-hop headers)
            Response.StatusCode = (int)response.StatusCode;
            
            foreach (var header in response.Headers)
            {
                if (BlockedForwardResponseHeaders.Contains(header.Key)) continue;
                Response.Headers[header.Key] = header.Value.ToArray();
            }
            foreach (var header in response.Content.Headers)
            {
                if (BlockedForwardResponseHeaders.Contains(header.Key)) continue;
                Response.Headers[header.Key] = header.Value.ToArray();
            }

            var stream = await response.Content.ReadAsStreamAsync();
            return File(stream, response.Content.Headers.ContentType?.ToString() ?? "application/octet-stream");
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Plugin Proxy Failed for plugin {PluginId}", id);
            return StatusCode(502, _env.IsDevelopment() ? $"Plugin Proxy Error: {ex.Message}" : "Plugin upstream unavailable.");
        }
    }
}

public class AnyMethodAttribute : RouteAttribute
{
    public AnyMethodAttribute(string template) : base(template) {}
    public AnyMethodAttribute() : base("") {}
}
