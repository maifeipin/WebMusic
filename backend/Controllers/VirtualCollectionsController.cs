using System.Security.Claims;
using Microsoft.AspNetCore.Authorization;
using Microsoft.AspNetCore.Mvc;
using WebMusic.Backend.Models;
using WebMusic.Backend.Services;

namespace WebMusic.Backend.Controllers;

[Route("api/virtual-collections")]
[ApiController]
[Authorize]
public class VirtualCollectionsController : ControllerBase
{
    private readonly IVirtualCollectionService _service;

    public VirtualCollectionsController(IVirtualCollectionService service)
    {
        _service = service;
    }

    private int GetUserId()
    {
        var claim = User.FindFirst("sub") ?? User.FindFirst(ClaimTypes.NameIdentifier);
        return claim != null && int.TryParse(claim.Value, out var userId) ? userId : 0;
    }

    [HttpGet]
    public async Task<ActionResult<List<VirtualCollection>>> List(CancellationToken cancellationToken = default)
    {
        var list = await _service.ListAsync(GetUserId(), cancellationToken);
        return Ok(list);
    }

    [HttpGet("{id:int}")]
    public async Task<ActionResult<VirtualCollection>> GetById(int id, CancellationToken cancellationToken = default)
    {
        var item = await _service.GetByIdAsync(GetUserId(), id, cancellationToken);
        if (item == null) return NotFound();
        return Ok(item);
    }

    [HttpPost]
    public async Task<ActionResult<VirtualCollection>> Create(
        [FromBody] VirtualCollectionUpsertRequest request,
        CancellationToken cancellationToken = default)
    {
        if (string.IsNullOrWhiteSpace(request.Name))
        {
            return BadRequest("Name is required.");
        }

        try
        {
            var created = await _service.CreateAsync(GetUserId(), request, cancellationToken);
            return CreatedAtAction(nameof(GetById), new { id = created.Id }, created);
        }
        catch (System.Text.Json.JsonException ex)
        {
            return BadRequest($"Invalid FilterRuleJson: {ex.Message}");
        }
    }

    [HttpPut("{id:int}")]
    public async Task<ActionResult<VirtualCollection>> Update(
        int id,
        [FromBody] VirtualCollectionUpsertRequest request,
        CancellationToken cancellationToken = default)
    {
        try
        {
            var updated = await _service.UpdateAsync(GetUserId(), id, request, cancellationToken);
            if (updated == null) return NotFound();
            return Ok(updated);
        }
        catch (System.Text.Json.JsonException ex)
        {
            return BadRequest($"Invalid FilterRuleJson: {ex.Message}");
        }
    }

    [HttpDelete("{id:int}")]
    public async Task<IActionResult> Delete(int id, CancellationToken cancellationToken = default)
    {
        var deleted = await _service.DeleteAsync(GetUserId(), id, cancellationToken);
        if (!deleted) return NotFound();
        return NoContent();
    }

    /// <summary>
    /// Executes the VirtualCollection's dynamic filter rule scoped to the current user,
    /// applying pinned and excluded item overrides.
    /// </summary>
    [HttpGet("{id:int}/items")]
    public async Task<ActionResult<VirtualCollectionExecutionResult>> Execute(
        int id,
        [FromQuery] int page = 1,
        [FromQuery] int pageSize = 50,
        CancellationToken cancellationToken = default)
    {
        var result = await _service.ExecuteAsync(
            GetUserId(),
            User.IsInRole("Admin"),
            id,
            page,
            pageSize,
            cancellationToken);

        if (result == null) return NotFound();
        return Ok(result);
    }
}
